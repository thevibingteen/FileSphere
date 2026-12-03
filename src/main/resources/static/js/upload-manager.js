// Unified multi-file, navigation-independent, resumable upload queue and durable finalization manager.
// Supports bounded small-file concurrency + single-large-file multipart concurrency (3 parts per session),
// persists queue state & FileSystemFileHandle references in IndexedDB, synchronizes across tabs via Web Locks
// and BroadcastChannel, and reconciles authoritative server state across navigation, reloads, and restarts.

(function (window) {
    'use strict';

    const IDB_NAME = 'filesphere_uploads_v2';
    const IDB_STORE = 'queue_items';
    const BROADCAST_NAME = 'filesphere_uploads_bc';
    const DOCK_EXPANDED_KEY = 'filesphere_dock_expanded';
    const MAX_PART_ATTEMPTS = 4;
    const URL_BATCH_SIZE = 20;

    const STATES = {
        QUEUED: 'QUEUED',
        UPLOADING: 'UPLOADING',
        PAUSED: 'PAUSED',
        FINALIZING: 'FINALIZING',
        VERIFYING_INTEGRITY: 'VERIFYING_INTEGRITY',
        COMPLETED: 'COMPLETED',
        FAILED_RETRYABLE: 'FAILED_RETRYABLE',
        CANCELLED: 'CANCELLED'
    };

    const ACTIVE_STATES = new Set([
        STATES.QUEUED,
        STATES.UPLOADING,
        STATES.PAUSED,
        STATES.FINALIZING,
        STATES.VERIFYING_INTEGRITY
    ]);

    const DEFAULT_CONFIG = {
        storageProvider: 'local',
        uploadMode: 'SERVER_CHUNKED',
        maxProxyUploadBytes: 25 * 1024 * 1024,
        maxMultipartFileSizeBytes: 5 * 1024 * 1024 * 1024,
        partSizeBytes: 16 * 1024 * 1024,
        allowedExtensions: ['pdf', 'doc', 'docx', 'txt', 'jpg', 'jpeg', 'png', 'zip', 'mkv', 'mp4', 'mov', 'avi', 'webm'],
        storageQuotaBytes: 10 * 1024 * 1024 * 1024,
        storageUsedBytes: 0,
        reservedBytes: 0,
        remainingQuotaBytes: 10 * 1024 * 1024 * 1024,
        maxConcurrentSmallUploads: 2,
        maxConcurrentLargeUploads: 1,
        multipartPartConcurrency: 3
    };

    let dbPromise = null;
    let isPageUnloading = false;
    let initStarted = false;
    let startupPruned = false;
    let lastLoadedOwnerId = null;
    let dockRoot = null;
    let pollTimer = null;
    let pumpScheduled = false;
    let uploadConfig = { ...DEFAULT_CONFIG };
    let dockExpanded = localStorage.getItem(DOCK_EXPANDED_KEY) !== 'false';

    const itemMemoryFiles = new Map();     // queueItemId -> File
    const activeRunners = new Map();       // queueItemId -> { paused, cancelled, unloading, slotKind, activeXhrs, waiters }
    const queueItems = new Map();          // queueItemId -> persisted item record
    const progressState = new Map();       // queueItemId -> { speedBps, etaSeconds }
    const itemCompletionWaiters = new Map(); // queueItemId -> Set<{ resolve, reject }>
    const activeMonitors = new Map();      // queueItemId -> Promise
    const retryFinalizeAt = new Map();     // sessionId -> timestamp ms
    const finalizedClientSessions = new Set();
    const subscribers = new Set();

    let channel = null;
    try {
        if (typeof BroadcastChannel !== 'undefined') {
            channel = new BroadcastChannel(BROADCAST_NAME);
        }
    } catch (_) {
        channel = null;
    }

    window.addEventListener('pagehide', () => {
        isPageUnloading = true;
        activeRunners.forEach((runner) => {
            runner.unloading = true;
            runner.activeXhrs.forEach((xhr) => {
                try { xhr.abort(); } catch (_) {}
            });
        });
    });

    window.addEventListener('beforeunload', () => {
        isPageUnloading = true;
    });

    if (channel) {
        channel.onmessage = (event) => {
            const msg = event && event.data;
            if (!msg || !msg.queueItemId) return;
            if (msg.type === 'progress') {
                const existing = queueItems.get(msg.queueItemId);
                if (existing) {
                    existing.uploadedBytes = msg.uploadedBytes;
                    existing.state = msg.state || existing.state;
                    existing.completedCount = msg.completedCount;
                    existing.phaseLabel = msg.phaseLabel || null;
                    progressState.set(msg.queueItemId, {
                        speedBps: msg.speedBps || 0,
                        etaSeconds: msg.etaSeconds != null ? msg.etaSeconds : -1
                    });
                    renderAll();
                    notifySubscribers('progress', existing.sessionId || existing.queueItemId, existing, existing);
                } else {
                    refreshFromBackend({ autoResumeActive: false });
                }
            } else if (msg.type === 'removed') {
                const existing = queueItems.get(msg.queueItemId);
                if (existing) {
                    existing.state = STATES.CANCELLED;
                    existing.phaseLabel = null;
                }
                progressState.delete(msg.queueItemId);
                renderAll();
                notifySubscribers('cancelled', existing ? (existing.sessionId || msg.queueItemId) : msg.queueItemId, null, existing || null);
            } else if (msg.type === 'completed') {
                const existing = queueItems.get(msg.queueItemId);
                if (existing) {
                    existing.state = STATES.COMPLETED;
                    existing.uploadedBytes = existing.declaredSize;
                    existing.completedFileId = msg.file && msg.file.id ? msg.file.id : existing.completedFileId;
                    existing.checksum = msg.file && msg.file.checksum ? msg.file.checksum : existing.checksum;
                    existing.phaseLabel = null;
                    existing.errorMessage = null;
                }
                progressState.delete(msg.queueItemId);
                renderAll();
                notifySubscribers('completed', existing ? (existing.sessionId || msg.queueItemId) : msg.queueItemId, msg.file || null, existing || null);
            } else if (msg.type === 'updated') {
                refreshFromBackend({ autoResumeActive: false });
            }
        };
    }

    function postBc(payload) {
        try {
            if (channel) channel.postMessage(payload);
        } catch (_) {}
    }

    function subscribe(fn) {
        subscribers.add(fn);
        return () => subscribers.delete(fn);
    }

    function notifySubscribers(eventType, sessionOrItemId, data = null, itemRecord = null) {
        subscribers.forEach((fn) => {
            try { fn(eventType, sessionOrItemId, data, itemRecord); } catch (_) {}
        });
    }

    function makeUuid() {
        if (window.crypto && typeof window.crypto.randomUUID === 'function') {
            return window.crypto.randomUUID();
        }
        return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
            const r = Math.floor(Math.random() * 16);
            return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
        });
    }

    function getCurrentOwnerId() {
        const u = typeof getCurrentUser === 'function' ? getCurrentUser() : null;
        return u && u.id ? u.id : null;
    }

    function openDb() {
        if (dbPromise) return dbPromise;
        dbPromise = new Promise((resolve) => {
            if (!window.indexedDB) {
                resolve(null);
                return;
            }
            const req = window.indexedDB.open(IDB_NAME, 1);
            req.onupgradeneeded = () => {
                const db = req.result;
                if (!db.objectStoreNames.contains(IDB_STORE)) {
                    db.createObjectStore(IDB_STORE, { keyPath: 'queueItemId' });
                }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => resolve(null);
        });
        return dbPromise;
    }

    async function idbGetAll() {
        const db = await openDb();
        if (!db) return [];
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readonly');
                const req = tx.objectStore(IDB_STORE).getAll();
                req.onsuccess = () => resolve(Array.isArray(req.result) ? req.result : []);
                req.onerror = () => resolve([]);
            } catch (_) {
                resolve([]);
            }
        });
    }

    async function idbGet(queueItemId) {
        const db = await openDb();
        if (!db) return null;
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readonly');
                const req = tx.objectStore(IDB_STORE).get(queueItemId);
                req.onsuccess = () => resolve(req.result || null);
                req.onerror = () => resolve(null);
            } catch (_) {
                resolve(null);
            }
        });
    }

    async function idbPut(record) {
        const db = await openDb();
        if (!db || !record || !record.queueItemId) return;
        const persistable = { ...record };
        delete persistable.file;
        persistable.updatedAt = new Date().toISOString();
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readwrite');
                tx.objectStore(IDB_STORE).put(persistable);
                tx.oncomplete = () => resolve();
                tx.onerror = () => resolve();
            } catch (_) {
                resolve();
            }
        });
    }

    async function idbDelete(queueItemId) {
        const db = await openDb();
        if (!db) return;
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readwrite');
                tx.objectStore(IDB_STORE).delete(queueItemId);
                tx.oncomplete = () => resolve();
                tx.onerror = () => resolve();
            } catch (_) {
                resolve();
            }
        });
    }

    function parseJsonSafe(text) {
        try {
            return text ? JSON.parse(text) : null;
        } catch (_) {
            return null;
        }
    }

    function formatHttpError(status, parsed, fallbackPrefix) {
        const serverMsg = parsed && parsed.message ? parsed.message : null;
        if (status === 423 || (parsed && parsed.errorCode === 'PROTECTIVE_MODE_ACTIVE')) {
            try {
                window.dispatchEvent(new CustomEvent('fs-protection-blocked', { detail: parsed || {} }));
            } catch (_) {}
            return serverMsg || 'Automatic Protective Mode is active. Review alerts in the Security Center to release protection.';
        }
        if (status === 401) return serverMsg || 'Your session has expired. Please sign in again.';
        if (status === 413) return serverMsg || 'Upload rejected (HTTP 413): file exceeds size limit or storage quota.';
        if (status === 409) return serverMsg || 'This file already exists in your workspace.';
        if (status === 410) return serverMsg || 'Upload session expired or was cancelled.';
        if (status === 400 || status === 403 || status === 404) return serverMsg || (fallbackPrefix + ' (HTTP ' + status + ').');
        return serverMsg || (fallbackPrefix + ' (HTTP ' + status + ').');
    }

    function getExtension(filename) {
        if (!filename || !filename.includes('.')) return '';
        return filename.slice(filename.lastIndexOf('.') + 1).trim().toLowerCase();
    }

    function inferUploadContentType(file) {
        if (file && file.type) return file.type;
        const ext = getExtension(file && file.name ? file.name : '');
        if (ext === 'mkv') return 'video/x-matroska';
        if (ext === 'mp4') return 'video/mp4';
        if (ext === 'mov') return 'video/quicktime';
        if (ext === 'avi') return 'video/x-msvideo';
        if (ext === 'webm') return 'video/webm';
        return '';
    }

    function fileTypeBadgeMeta(filename, contentType) {
        const ext = getExtension(filename);
        if (ext === 'pdf') return { label: 'PDF', cls: 'ft-pdf' };
        if (ext === 'doc' || ext === 'docx') return { label: ext.toUpperCase(), cls: 'ft-doc' };
        if (['jpg', 'jpeg', 'png'].includes(ext)) return { label: ext.toUpperCase(), cls: 'ft-img' };
        if (['mkv', 'mp4', 'mov', 'avi', 'webm'].includes(ext)) return { label: ext.toUpperCase(), cls: 'ft-vid' };
        if (ext === 'zip') return { label: 'ZIP', cls: 'ft-zip' };
        if (ext === 'txt') return { label: 'TXT', cls: 'ft-txt' };
        if (contentType && contentType.startsWith('image/')) return { label: 'IMG', cls: 'ft-img' };
        if (contentType && contentType.startsWith('video/')) return { label: 'VID', cls: 'ft-vid' };
        return { label: ext ? ext.slice(0, 4).toUpperCase() : 'FILE', cls: 'ft-other' };
    }

    function fmtBytes(n) {
        return typeof fsFormatSize === 'function' ? fsFormatSize(n) : String(n) + ' B';
    }

    function formatRate(bytesPerSec) {
        if (!Number.isFinite(bytesPerSec) || bytesPerSec <= 0) return 'Calculating speed...';
        return fmtBytes(bytesPerSec) + '/s';
    }

    function formatEta(seconds) {
        if (!Number.isFinite(seconds) || seconds < 0) return '';
        const rounded = Math.ceil(seconds);
        if (rounded < 60) return rounded + 's left';
        const mins = Math.floor(rounded / 60);
        const secs = rounded % 60;
        if (mins < 60) return mins + 'm ' + (secs < 10 ? '0' : '') + secs + 's left';
        const hrs = Math.floor(mins / 60);
        const remMins = mins % 60;
        return hrs + 'h ' + (remMins < 10 ? '0' : '') + remMins + 'm left';
    }

    function toPartMap(partsList) {
        const map = {};
        if (Array.isArray(partsList)) {
            partsList.forEach((p) => {
                if (p && p.partNumber >= 1 && p.eTag) {
                    map[p.partNumber] = { partNumber: p.partNumber, eTag: p.eTag, sizeBytes: p.sizeBytes || 0 };
                }
            });
        } else if (partsList && typeof partsList === 'object') {
            Object.values(partsList).forEach((p) => {
                if (p && p.partNumber >= 1 && p.eTag) {
                    map[p.partNumber] = { partNumber: p.partNumber, eTag: p.eTag, sizeBytes: p.sizeBytes || 0 };
                }
            });
        }
        return map;
    }

    function sumCompletedMapBytes(partMap) {
        return Object.values(partMap).reduce((sum, p) => sum + (Number(p.sizeBytes) || 0), 0);
    }

    async function refreshUploadConfig() {
        try {
            const res = await authFetch('/api/files/upload-config');
            if (res.ok) {
                const data = await res.json();
                uploadConfig = Object.assign({}, DEFAULT_CONFIG, uploadConfig, data || {});
                notifySubscribers('config', null, uploadConfig, null);
            }
        } catch (_) {}
        return uploadConfig;
    }

    function getAllowedExtensions() {
        return Array.isArray(uploadConfig.allowedExtensions) && uploadConfig.allowedExtensions.length > 0
            ? uploadConfig.allowedExtensions
            : DEFAULT_CONFIG.allowedExtensions;
    }

    function shouldUseMultipart(file, cfg = uploadConfig) {
        if (!file) return false;
        const maxProxy = cfg.maxProxyUploadBytes || DEFAULT_CONFIG.maxProxyUploadBytes;
        const partSize = cfg.partSizeBytes || DEFAULT_CONFIG.partSizeBytes;
        if (file.size > maxProxy) return true;
        return cfg.uploadMode === 'S3_PRESIGNED' && file.size > partSize;
    }

    function computeUnreservedQueuedBytes(excludeQueueItemId = null) {
        let pending = 0;
        queueItems.forEach((item) => {
            if (excludeQueueItemId && item.queueItemId === excludeQueueItemId) return;
            if (item.state !== STATES.QUEUED && item.state !== STATES.UPLOADING) return;
            // Multipart items that already created a backend session are already counted inside backend reservedBytes!
            if (item.uploadKind === 'MULTIPART' && item.sessionId) return;
            pending += Number(item.declaredSize) || 0;
        });
        return pending;
    }

    function getProjectedAvailableQuota(cfg = uploadConfig, excludeQueueItemId = null) {
        if (!cfg || !cfg.storageQuotaBytes) {
            return Number.MAX_SAFE_INTEGER;
        }
        const remainingBackend = Math.max(0, Number(cfg.remainingQuotaBytes) || 0);
        const unreservedLocal = computeUnreservedQueuedBytes(excludeQueueItemId);
        return Math.max(0, remainingBackend - unreservedLocal);
    }

    function validateFileBasic(file, cfg = uploadConfig) {
        const allowed = Array.isArray(cfg.allowedExtensions) && cfg.allowedExtensions.length > 0
            ? cfg.allowedExtensions
            : DEFAULT_CONFIG.allowedExtensions;
        if (!file) {
            return { valid: false, retryable: false, reason: 'No file selected.' };
        }
        if (file.size === 0) {
            return { valid: false, retryable: false, reason: 'Cannot upload "' + file.name + '": file is empty (0 B).' };
        }
        const ext = getExtension(file.name);
        if (!ext) {
            return { valid: false, retryable: false, reason: 'Cannot upload "' + file.name + '": missing file extension. Allowed: ' + allowed.join(', ') + '.' };
        }
        if (!allowed.includes(ext)) {
            return { valid: false, retryable: false, reason: 'Unsupported file type ".' + ext + '". Allowed: ' + allowed.join(', ') + '.' };
        }
        const maxBytes = cfg.maxMultipartFileSizeBytes || DEFAULT_CONFIG.maxMultipartFileSizeBytes;
        if (file.size > maxBytes) {
            return { valid: false, retryable: false, reason: 'Exceeds maximum allowed size of ' + fmtBytes(maxBytes) + '.' };
        }
        return { valid: true, retryable: true, reason: null };
    }

    function evaluateFilesBatch(entries, cfg = uploadConfig, extraReservedBytes = 0) {
        let projectedRemaining = Math.max(0, getProjectedAvailableQuota(cfg) - Math.max(0, extraReservedBytes));
        return (entries || []).map((entry) => {
            const file = entry && entry.file ? entry.file : entry;
            const basic = validateFileBasic(file, cfg);
            const uploadKind = shouldUseMultipart(file, cfg) ? 'MULTIPART' : 'STANDARD';
            if (!basic.valid) {
                return {
                    file,
                    fileHandle: entry ? (entry.fileHandle || null) : null,
                    uploadKind,
                    valid: false,
                    quotaExceeded: false,
                    retryable: false,
                    reason: basic.reason
                };
            }
            if (cfg.storageQuotaBytes > 0 && file.size > projectedRemaining) {
                return {
                    file,
                    fileHandle: entry ? (entry.fileHandle || null) : null,
                    uploadKind,
                    valid: false,
                    quotaExceeded: true,
                    retryable: true,
                    reason: 'Exceeds remaining account quota (' + fmtBytes(projectedRemaining) + ' available, need ' + fmtBytes(file.size) + ').'
                };
            }
            projectedRemaining = Math.max(0, projectedRemaining - file.size);
            return {
                file,
                fileHandle: entry ? (entry.fileHandle || null) : null,
                uploadKind,
                valid: true,
                quotaExceeded: false,
                retryable: true,
                reason: null
            };
        });
    }

    function findDuplicateActiveQueueItem(file, folderId, targetFileId) {
        const list = Array.from(queueItems.values());
        return list.find((item) => {
            if (!ACTIVE_STATES.has(item.state)) return false;
            return item.filename === file.name
                && Number(item.declaredSize) === Number(file.size)
                && Number(item.fileLastModified) === Number(file.lastModified)
                && (item.folderId || null) === (folderId || null)
                && (item.targetFileId || null) === (targetFileId || null);
        }) || null;
    }

    function verifyMatchingFile(file, session) {
        if (!file || !session) return 'No file selected.';
        if (file.name !== session.filename) {
            return 'Selected file "' + file.name + '" does not match "' + session.filename + '". Please choose the exact original file.';
        }
        if (file.size !== session.declaredSize) {
            return 'Selected file size (' + fmtBytes(file.size) + ') does not match original size (' + fmtBytes(session.declaredSize) + ').';
        }
        if (session.fileLastModified != null && Number.isFinite(Number(session.fileLastModified))
                && file.lastModified !== Number(session.fileLastModified)) {
            return 'Selected file timestamp does not match original "' + session.filename + '".';
        }
        return null;
    }

    function resolveItemWaiters(queueItemId, value) {
        const waiters = itemCompletionWaiters.get(queueItemId);
        if (!waiters) return;
        itemCompletionWaiters.delete(queueItemId);
        waiters.forEach((w) => {
            try { w.resolve(value); } catch (_) {}
        });
    }

    function rejectItemWaiters(queueItemId, err) {
        const waiters = itemCompletionWaiters.get(queueItemId);
        if (!waiters) return;
        itemCompletionWaiters.delete(queueItemId);
        waiters.forEach((w) => {
            try { w.reject(err); } catch (_) {}
        });
    }

    function waitForQueueItemCompletion(queueItemId) {
        const item = queueItems.get(queueItemId);
        if (item && item.state === STATES.COMPLETED) {
            return Promise.resolve(item.completedFile || { id: item.completedFileId, originalName: item.filename, size: item.declaredSize, checksum: item.checksum });
        }
        return new Promise((resolve, reject) => {
            if (!itemCompletionWaiters.has(queueItemId)) {
                itemCompletionWaiters.set(queueItemId, new Set());
            }
            itemCompletionWaiters.get(queueItemId).add({ resolve, reject });
        });
    }

    async function computeSha256HexIfSupported(file) {
        if (!file || file.size > 32 * 1024 * 1024 || !window.crypto || !window.crypto.subtle || typeof file.arrayBuffer !== 'function') {
            return null;
        }
        try {
            const buf = await file.arrayBuffer();
            const digest = await window.crypto.subtle.digest('SHA-256', buf);
            return Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, '0')).join('');
        } catch (_) {
            return null;
        }
    }

    function isExpiredPresignedResponse(status, responseText) {
        if (status === 403 || status === 400) {
            const lower = (responseText || '').toLowerCase();
            if (lower.includes('expired') || lower.includes('request has expired') || lower.includes('token') || status === 403) {
                return true;
            }
        }
        return false;
    }

    function createAbortControlError(runner) {
        if (runner && (runner.unloading || isPageUnloading)) {
            return Object.assign(new Error('Page navigating'), { isUnload: true });
        }
        if (runner && runner.paused) {
            return Object.assign(new Error('Upload paused'), { isPause: true });
        }
        if (runner && runner.cancelled) {
            return Object.assign(new Error('Upload cancelled by user.'), { isAbort: true });
        }
        return null;
    }

    function wakeRunnerWaiters(runner) {
        if (!runner || !runner.waiters) return;
        runner.waiters.forEach((fn) => {
            try { fn(); } catch (_) {}
        });
    }

    async function waitForOnlineOrDelay(ms, runner = null) {
        if (runner && (runner.paused || runner.cancelled || runner.unloading || isPageUnloading)) {
            return;
        }
        const waitMs = !navigator.onLine ? Math.max(ms, 8000) : ms;
        await new Promise((resolve) => {
            let done = false;
            let timerId = null;
            const finish = () => {
                if (done) return;
                done = true;
                if (timerId) clearTimeout(timerId);
                window.removeEventListener('online', finish);
                if (runner && runner.waiters) runner.waiters.delete(finish);
                resolve();
            };
            if (runner && runner.waiters) runner.waiters.add(finish);
            if (!navigator.onLine) window.addEventListener('online', finish, { once: true });
            timerId = setTimeout(finish, waitMs);
        });
    }

    async function fetchJsonWithRetry(url, fetchOptions, runner, statusRecord, waitLabel, fallbackError) {
        let attempt = 0;
        let offlineWaits = 0;
        while (true) {
            const ctrlErr = createAbortControlError(runner);
            if (ctrlErr) throw ctrlErr;

            if (!navigator.onLine && offlineWaits < 15) {
                offlineWaits++;
                if (statusRecord) {
                    statusRecord.phaseLabel = waitLabel || 'Waiting for internet connection...';
                    renderAll();
                    notifySubscribers('progress', statusRecord.sessionId || statusRecord.queueItemId, statusRecord, statusRecord);
                }
                await waitForOnlineOrDelay(4000, runner);
                continue;
            }

            attempt++;
            try {
                const res = await authFetch(url, fetchOptions);
                const data = await res.json().catch(() => ({}));
                if (res.ok) {
                    if (statusRecord) statusRecord.phaseLabel = null;
                    return { ok: true, status: res.status, data };
                }
                if (res.status < 500 || attempt >= MAX_PART_ATTEMPTS) {
                    return { ok: false, status: res.status, data };
                }
            } catch (err) {
                const ctrlAfter = createAbortControlError(runner);
                if (ctrlAfter) throw ctrlAfter;
                if (!navigator.onLine && offlineWaits < 15) {
                    offlineWaits++;
                    if (statusRecord) {
                        statusRecord.phaseLabel = waitLabel || 'Waiting for internet connection...';
                        renderAll();
                        notifySubscribers('progress', statusRecord.sessionId || statusRecord.queueItemId, statusRecord, statusRecord);
                    }
                    await waitForOnlineOrDelay(4000, runner);
                    continue;
                }
                if (attempt >= MAX_PART_ATTEMPTS) {
                    const wrapped = new Error(err && err.message ? err.message : (fallbackError || 'Network error'));
                    wrapped.isNetwork = true;
                    throw wrapped;
                }
            }
            if (statusRecord) {
                statusRecord.phaseLabel = waitLabel || 'Reconnecting...';
                renderAll();
            }
            await waitForOnlineOrDelay(Math.min(8000, 800 * Math.pow(2, attempt - 1)), runner);
        }
    }

    async function executeWithSessionLock(lockKey, workFn) {
        if (navigator.locks && typeof navigator.locks.request === 'function') {
            return navigator.locks.request('filesphere_upload_' + lockKey, { ifAvailable: true }, async (lock) => {
                if (!lock) return { lockedElsewhere: true };
                return workFn();
            });
        }
        return workFn();
    }

    function uploadSinglePartXhr(url, blob, isServerChunked, runner, onLoaded) {
        return new Promise((resolve, reject) => {
            const xhr = new XMLHttpRequest();
            runner.activeXhrs.add(xhr);
            xhr.open('PUT', url, true);
            if (isServerChunked) {
                xhr.setRequestHeader('Authorization', 'Bearer ' + getToken());
                xhr.setRequestHeader('Content-Type', 'application/octet-stream');
            }

            xhr.upload.onprogress = (e) => {
                if (e.lengthComputable && onLoaded) onLoaded(e.loaded);
            };

            xhr.onload = () => {
                runner.activeXhrs.delete(xhr);
                if (xhr.status >= 200 && xhr.status < 300) {
                    if (isServerChunked) {
                        const parsed = parseJsonSafe(xhr.responseText);
                        if (!parsed || !parsed.eTag) {
                            reject(new Error('Server chunk upload response did not include an ETag.'));
                            return;
                        }
                        resolve({ eTag: parsed.eTag, sizeBytes: parsed.sizeBytes || blob.size });
                    } else {
                        const eTag = xhr.getResponseHeader('ETag') || xhr.getResponseHeader('etag');
                        if (!eTag) {
                            reject(new Error('S3 bucket CORS configuration did not expose the ETag header required for multipart completion.'));
                            return;
                        }
                        resolve({ eTag, sizeBytes: blob.size });
                    }
                    return;
                }
                const parsedErr = parseJsonSafe(xhr.responseText);
                const err = new Error(formatHttpError(xhr.status, parsedErr, 'Part upload failed'));
                err.httpStatus = xhr.status;
                err.responseText = xhr.responseText || '';
                reject(err);
            };

            xhr.onerror = () => {
                runner.activeXhrs.delete(xhr);
                if (runner.unloading || isPageUnloading) reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                else if (runner.paused) reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                else if (runner.cancelled) reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
                else reject(new Error(navigator.onLine ? 'Network error during chunk upload.' : 'Network offline during chunk upload.'));
            };

            xhr.ontimeout = () => {
                runner.activeXhrs.delete(xhr);
                reject(new Error('Chunk upload timed out.'));
            };

            xhr.onabort = () => {
                runner.activeXhrs.delete(xhr);
                if (runner.unloading || isPageUnloading) reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                else if (runner.paused) reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                else reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
            };

            xhr.send(blob);
        });
    }

    function xhrSmallUpload(url, formData, runner, onProgress) {
        return new Promise((resolve, reject) => {
            const xhr = new XMLHttpRequest();
            runner.activeXhrs.add(xhr);
            xhr.open('POST', url, true);
            xhr.setRequestHeader('Authorization', 'Bearer ' + getToken());

            const startedAt = Date.now();
            xhr.upload.onprogress = (e) => {
                if (e.lengthComputable && onProgress) {
                    const elapsedSec = Math.max(0.1, (Date.now() - startedAt) / 1000);
                    const speedBps = e.loaded / elapsedSec;
                    const etaSeconds = speedBps > 0 ? Math.max(0, (e.total - e.loaded) / speedBps) : -1;
                    onProgress(e.loaded, e.total, speedBps, etaSeconds);
                }
            };

            xhr.onload = () => {
                runner.activeXhrs.delete(xhr);
                const parsed = parseJsonSafe(xhr.responseText);
                if (xhr.status >= 200 && xhr.status < 300) {
                    resolve(parsed || {});
                    return;
                }
                const err = new Error(formatHttpError(xhr.status, parsed, 'Server rejected upload'));
                err.httpStatus = xhr.status;
                reject(err);
            };

            xhr.onerror = () => {
                runner.activeXhrs.delete(xhr);
                if (runner.unloading || isPageUnloading) reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                else if (runner.paused) reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                else if (runner.cancelled) reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
                else reject(new Error(navigator.onLine ? 'Cannot reach FileSphere backend server.' : 'Network offline during upload.'));
            };

            xhr.ontimeout = () => {
                runner.activeXhrs.delete(xhr);
                reject(new Error('Upload timed out waiting for server response.'));
            };

            xhr.onabort = () => {
                runner.activeXhrs.delete(xhr);
                if (runner.unloading || isPageUnloading) reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                else if (runner.paused) reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                else reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
            };

            xhr.send(formData);
        });
    }

    function schedulePump() {
        if (pumpScheduled || isPageUnloading) return;
        pumpScheduled = true;
        setTimeout(() => {
            pumpScheduled = false;
            pumpQueue();
        }, 0);
    }

    async function ensureFileForItem(item, { allowPrompt = false } = {}) {
        let file = itemMemoryFiles.get(item.queueItemId) || null;
        if (file) return file;

        if (item.fileHandle && typeof item.fileHandle.queryPermission === 'function') {
            try {
                let perm = await item.fileHandle.queryPermission({ mode: 'read' });
                if (perm !== 'granted' && allowPrompt && typeof item.fileHandle.requestPermission === 'function') {
                    perm = await item.fileHandle.requestPermission({ mode: 'read' });
                }
                if (perm === 'granted') {
                    const handleFile = await item.fileHandle.getFile();
                    const mismatch = verifyMatchingFile(handleFile, item);
                    if (mismatch) {
                        item.errorMessage = mismatch;
                        item.needsFileSelection = true;
                        await idbPut(item);
                        renderAll();
                        return null;
                    }
                    item.permissionRequired = false;
                    item.needsFileSelection = false;
                    itemMemoryFiles.set(item.queueItemId, handleFile);
                    return handleFile;
                }
                item.permissionRequired = true;
                if (allowPrompt) {
                    item.errorMessage = 'File permission denied. Choose the original file "' + item.filename + '" to resume.';
                }
                await idbPut(item);
                renderAll();
                return null;
            } catch (_) {
                item.needsFileSelection = true;
                item.permissionRequired = false;
                await idbPut(item);
            }
        }

        if (!allowPrompt) {
            item.needsFileSelection = true;
            await idbPut(item);
            renderAll();
            return null;
        }

        const picked = await promptForMatchingFile(item);
        if (!picked) return null;
        const mismatch = verifyMatchingFile(picked.file, item);
        if (mismatch) {
            item.errorMessage = mismatch;
            await idbPut(item);
            renderAll();
            notifySubscribers('error', item.sessionId || item.queueItemId, mismatch, item);
            if (typeof showToast === 'function') showToast(mismatch, 'error');
            return null;
        }
        itemMemoryFiles.set(item.queueItemId, picked.file);
        item.fileHandle = picked.fileHandle || item.fileHandle || null;
        item.needsFileSelection = false;
        item.permissionRequired = false;
        item.errorMessage = null;
        await idbPut(item);
        return picked.file;
    }

    async function promptForMatchingFile(session) {
        if (typeof window.showOpenFilePicker === 'function') {
            try {
                const handles = await window.showOpenFilePicker({ multiple: false });
                if (!handles || !handles[0]) return null;
                const handle = handles[0];
                const file = await handle.getFile();
                return { file, fileHandle: handle };
            } catch (err) {
                if (err && err.name === 'AbortError') return null;
            }
        }
        return new Promise((resolve) => {
            const input = document.createElement('input');
            input.type = 'file';
            input.onchange = () => {
                const file = input.files && input.files[0];
                resolve(file ? { file, fileHandle: null } : null);
            };
            input.click();
        });
    }

    function countRunningSlots() {
        let small = 0;
        let large = 0;
        activeRunners.forEach((runner, qid) => {
            const item = queueItems.get(qid);
            if (runner.slotKind === 'SMALL') small++;
            else if (runner.slotKind === 'LARGE' && item && item.state === STATES.UPLOADING) large++;
        });
        return { small, large };
    }

    async function pumpQueue() {
        if (isPageUnloading) return;
        const maxSmall = Math.max(1, Number(uploadConfig.maxConcurrentSmallUploads) || 2);
        const maxLarge = Math.max(1, Number(uploadConfig.maxConcurrentLargeUploads) || 1);

        const ordered = Array.from(queueItems.values()).sort((a, b) =>
            String(a.createdAt || '').localeCompare(String(b.createdAt || ''))
        );

        const { small: initialSmall, large: initialLarge } = countRunningSlots();
        let runningSmall = initialSmall;
        let runningLarge = initialLarge;

        for (const item of ordered) {
            if (item.state !== STATES.QUEUED) continue;
            if (activeRunners.has(item.queueItemId)) continue;
            if (item.needsFileSelection || item.permissionRequired) continue;

            if (item.uploadKind === 'STANDARD') {
                if (runningSmall >= maxSmall) continue;
                runningSmall++;
                runSmallQueueItem(item).catch(() => {});
            } else {
                if (runningLarge >= maxLarge) continue;
                runningLarge++;
                runMultipartQueueItem(item).catch(() => {});
            }
        }
    }

    async function runSmallQueueItem(item) {
        if (activeRunners.has(item.queueItemId) || isPageUnloading) return;

        const file = await ensureFileForItem(item, { allowPrompt: false });
        if (!file) {
            schedulePump();
            return;
        }

        const runner = {
            paused: false,
            cancelled: false,
            unloading: false,
            slotKind: 'SMALL',
            activeXhrs: new Set(),
            waiters: new Set()
        };
        activeRunners.set(item.queueItemId, runner);

        try {
            item.state = STATES.UPLOADING;
            item.errorMessage = null;
            item.phaseLabel = 'Uploading...';
            if (!item.checksum) {
                const digest = await computeSha256HexIfSupported(file);
                if (digest) item.checksum = digest;
            }
            await idbPut(item);
            renderAll();
            notifySubscribers('started', item.queueItemId, item, item);

            const formData = new FormData();
            formData.append('file', file);
            if (!item.targetFileId && item.folderId) {
                formData.append('folderId', item.folderId);
            }
            const endpoint = item.targetFileId
                ? '/api/files/' + item.targetFileId + '/versions'
                : '/api/files/upload';

            const data = await xhrSmallUpload(endpoint, formData, runner, (loaded, total, speedBps, etaSeconds) => {
                if (runner.unloading || isPageUnloading) return;
                const cappedLoaded = Math.min(total, Math.round(loaded * 0.96));
                item.uploadedBytes = cappedLoaded;
                item.phaseLabel = loaded >= total ? 'Finalizing & verifying integrity...' : null;
                if (loaded >= total) {
                    item.state = STATES.VERIFYING_INTEGRITY;
                }
                progressState.set(item.queueItemId, { speedBps, etaSeconds });
                postBc({
                    type: 'progress',
                    queueItemId: item.queueItemId,
                    uploadedBytes: item.uploadedBytes,
                    state: item.state,
                    phaseLabel: item.phaseLabel,
                    speedBps,
                    etaSeconds
                });
                renderAll();
                notifySubscribers('progress', item.queueItemId, item, item);
            });

            if (runner.unloading || isPageUnloading) return;

            item.state = STATES.COMPLETED;
            item.uploadedBytes = data.size || item.declaredSize;
            item.completedFileId = data.id;
            item.completedFile = data;
            item.checksum = data.checksum || item.checksum;
            item.storageKey = item.objectKey || ('file:' + data.id);
            item.phaseLabel = null;
            item.errorMessage = null;
            progressState.delete(item.queueItemId);
            await idbPut(item);
            postBc({ type: 'completed', queueItemId: item.queueItemId, file: data });
            renderAll();
            notifySubscribers('completed', item.queueItemId, data, item);
            resolveItemWaiters(item.queueItemId, data);
            if (typeof showToast === 'function' && data.originalName) {
                showToast('Upload complete: ' + data.originalName, 'success');
            }
            refreshUploadConfig();
        } catch (err) {
            if (err && (err.isUnload || isPageUnloading)) return;
            if (err && err.isPause) {
                item.state = STATES.PAUSED;
                item.phaseLabel = null;
                await idbPut(item);
                renderAll();
                notifySubscribers('paused', item.queueItemId, item, item);
                return;
            }
            if (err && err.isAbort) {
                return;
            }
            item.state = STATES.FAILED_RETRYABLE;
            item.retryable = !(err && (err.httpStatus === 400 || err.httpStatus === 409));
            item.phaseLabel = null;
            item.errorMessage = (err && err.message) ? err.message : 'Upload failed.';
            progressState.delete(item.queueItemId);
            await idbPut(item);
            renderAll();
            notifySubscribers('error', item.queueItemId, item.errorMessage, item);
            if (typeof showToast === 'function') showToast(item.errorMessage, 'error');
            rejectItemWaiters(item.queueItemId, err || new Error(item.errorMessage));
        } finally {
            wakeRunnerWaiters(runner);
            activeRunners.delete(item.queueItemId);
            schedulePump();
        }
    }

    async function runMultipartQueueItem(item) {
        if (activeRunners.has(item.queueItemId) || isPageUnloading) return;

        const file = await ensureFileForItem(item, { allowPrompt: false });
        if (!file) {
            schedulePump();
            return;
        }

        const lockResult = await executeWithSessionLock(item.queueItemId, async () => {
            if (isPageUnloading) return { unloaded: true };

            const runner = {
                paused: false,
                cancelled: false,
                unloading: false,
                slotKind: 'LARGE',
                activeXhrs: new Set(),
                waiters: new Set()
            };
            activeRunners.set(item.queueItemId, runner);

            try {
                if (!item.sessionId) {
                    item.state = STATES.UPLOADING;
                    item.phaseLabel = 'Initializing upload session...';
                    await idbPut(item);
                    renderAll();
                    notifySubscribers('started', item.queueItemId, item, item);

                    const initEndpoint = item.targetFileId
                        ? '/api/files/' + item.targetFileId + '/versions/multipart/init'
                        : '/api/files/multipart/init';
                    const initPayload = {
                        filename: file.name,
                        contentType: inferUploadContentType(file),
                        size: file.size,
                        fileLastModified: file.lastModified,
                        clientUploadId: item.queueItemId
                    };
                    if (!item.targetFileId && item.folderId) {
                        initPayload.folderId = item.folderId;
                    }

                    const initRes = await authFetch(initEndpoint, {
                        method: 'POST',
                        body: JSON.stringify(initPayload)
                    });
                    const initData = await initRes.json().catch(() => ({}));
                    if (!initRes.ok) {
                        const err = new Error(formatHttpError(initRes.status, initData, 'Could not initialize multipart upload'));
                        err.httpStatus = initRes.status;
                        throw err;
                    }

                    item.sessionId = initData.sessionId;
                    item.uploadId = initData.uploadId;
                    item.objectKey = initData.objectKey;
                    item.storageKey = initData.objectKey;
                    item.uploadMode = initData.uploadMode;
                    item.partSizeBytes = initData.partSizeBytes;
                    item.totalParts = initData.totalParts;
                    item.expiresAt = initData.expiresAt;
                    await idbPut(item);
                    postBc({ type: 'updated', queueItemId: item.queueItemId, sessionId: item.sessionId });
                    refreshUploadConfig();
                }

                const sessionId = item.sessionId;
                const resumeResp = await fetchJsonWithRetry(
                    '/api/files/multipart/' + encodeURIComponent(sessionId) + '/resume',
                    { method: 'POST' },
                    runner,
                    item,
                    'Waiting for connection to resume...',
                    'Could not resume upload session'
                );
                const resumeData = resumeResp.data || {};
                if (!resumeResp.ok) {
                    const err = new Error(formatHttpError(resumeResp.status, resumeData, 'Could not resume upload session'));
                    err.httpStatus = resumeResp.status;
                    throw err;
                }

                if (resumeData.status === 'COMPLETED' && resumeData.completedFileId != null) {
                    const completedFile = await finalizeCompletedClientState(resumeData, item);
                    resolveItemWaiters(item.queueItemId, completedFile);
                    return completedFile;
                }
                if (resumeData.status === 'COMPLETING' || resumeData.status === 'FAILED_RETRYABLE') {
                    await applyServerStatusRecord(resumeData, item.fileHandle || null);
                    renderAll();
                    if (resumeData.status === 'FAILED_RETRYABLE') {
                        await triggerRecoveryFinalizeIfNeeded(queueItems.get(item.queueItemId));
                    }
                    activeRunners.delete(item.queueItemId);
                    schedulePump();
                    const completedFile = await monitorFinalizationStatus(item.queueItemId, sessionId);
                    resolveItemWaiters(item.queueItemId, completedFile);
                    return completedFile;
                }

                const completedMap = toPartMap(resumeData.completedParts || []);
                item.uploadId = resumeData.uploadId;
                item.objectKey = resumeData.objectKey;
                item.storageKey = resumeData.objectKey;
                item.uploadMode = resumeData.uploadMode;
                item.partSizeBytes = resumeData.partSizeBytes;
                item.totalParts = resumeData.totalParts;
                item.state = STATES.UPLOADING;
                item.completedParts = completedMap;
                item.completedCount = Object.keys(completedMap).length;
                item.uploadedBytes = sumCompletedMapBytes(completedMap);
                item.phaseLabel = null;
                item.errorMessage = null;
                item.lastActivityAt = resumeData.lastActivityAt;
                item.expiresAt = resumeData.expiresAt;
                await idbPut(item);
                renderAll();
                notifySubscribers('started', sessionId, item, item);

                const totalParts = item.totalParts;
                const partSizeBytes = item.partSizeBytes;
                const isServerChunked = item.uploadMode !== 'S3_PRESIGNED';
                const missingParts = Array.isArray(resumeData.missingPartNumbers)
                    ? resumeData.missingPartNumbers.slice()
                    : [];
                if (missingParts.length === 0) {
                    for (let p = 1; p <= totalParts; p++) {
                        if (!completedMap[p]) missingParts.push(p);
                    }
                }

                const inFlightLoaded = new Map();
                const baselineBytes = sumCompletedMapBytes(completedMap);
                const runStartedAt = Date.now();
                const presignedUrlCache = new Map();
                const presignedBatchPromises = new Map();

                const emitProgress = (phaseLabel = null) => {
                    if (runner.unloading || isPageUnloading) return;
                    const completedSum = sumCompletedMapBytes(completedMap);
                    let inFlightSum = 0;
                    inFlightLoaded.forEach((v) => { inFlightSum += v; });
                    const totalUploaded = Math.min(item.declaredSize, completedSum + inFlightSum);
                    const newlyUploaded = Math.max(0, totalUploaded - baselineBytes);
                    const elapsedSec = Math.max(0.15, (Date.now() - runStartedAt) / 1000);
                    const speedBps = newlyUploaded / elapsedSec;
                    const remainingBytes = Math.max(0, item.declaredSize - totalUploaded);
                    const etaSeconds = speedBps > 0 ? remainingBytes / speedBps : -1;
                    const completedCount = Object.keys(completedMap).length;

                    item.uploadedBytes = totalUploaded;
                    item.completedCount = completedCount;
                    item.phaseLabel = phaseLabel;

                    progressState.set(item.queueItemId, { speedBps, etaSeconds });
                    postBc({
                        type: 'progress',
                        queueItemId: item.queueItemId,
                        uploadedBytes: totalUploaded,
                        state: item.state,
                        completedCount,
                        phaseLabel,
                        speedBps,
                        etaSeconds
                    });
                    renderAll();
                    notifySubscribers('progress', sessionId, item, item);
                };

                async function getPartTargetUrl(partNumber, forceRefresh = false) {
                    if (isServerChunked) {
                        return '/api/files/multipart/' + encodeURIComponent(sessionId) + '/parts/' + partNumber;
                    }
                    if (!forceRefresh && presignedUrlCache.has(partNumber)) {
                        return presignedUrlCache.get(partNumber);
                    }
                    const batchIdx = Math.max(0, missingParts.indexOf(partNumber));
                    const sliceStart = forceRefresh ? batchIdx : Math.floor(batchIdx / URL_BATCH_SIZE) * URL_BATCH_SIZE;
                    const cacheKey = forceRefresh ? ('refresh-' + partNumber + '-' + Date.now()) : ('batch-' + sliceStart);

                    if (forceRefresh || !presignedBatchPromises.has(cacheKey)) {
                        const batchNumbers = forceRefresh ? [partNumber] : missingParts.slice(sliceStart, sliceStart + URL_BATCH_SIZE);
                        const batchPromise = (async () => {
                            const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId) + '/parts', {
                                method: 'POST',
                                body: JSON.stringify({ partNumbers: batchNumbers })
                            });
                            const data = await res.json().catch(() => ({}));
                            if (!res.ok) {
                                const err = new Error(formatHttpError(res.status, data, 'Could not fetch part upload URLs'));
                                err.httpStatus = res.status;
                                throw err;
                            }
                            (data.urls || []).forEach((entry) => presignedUrlCache.set(entry.partNumber, entry.url));
                        })();
                        if (!forceRefresh) presignedBatchPromises.set(cacheKey, batchPromise);
                        else await batchPromise;
                    }
                    if (!forceRefresh) await presignedBatchPromises.get(cacheKey);
                    return presignedUrlCache.get(partNumber);
                }

                async function confirmPartOnBackend(partNumber, eTag, sizeBytes) {
                    if (isServerChunked) return;
                    try {
                        const res = await authFetch(
                            '/api/files/multipart/' + encodeURIComponent(sessionId) + '/parts/' + partNumber + '/confirm',
                            { method: 'POST', body: JSON.stringify({ eTag, sizeBytes }) }
                        );
                        if (res.ok) {
                            const updated = await res.json().catch(() => null);
                            if (updated && updated.expiresAt) {
                                item.expiresAt = updated.expiresAt;
                                item.lastActivityAt = updated.lastActivityAt;
                            }
                        }
                    } catch (_) {}
                }

                emitProgress();

                let cursor = 0;
                const partConcurrency = Math.max(1, Number(uploadConfig.multipartPartConcurrency) || 3);
                async function worker() {
                    while (!runner.paused && !runner.cancelled && !runner.unloading && !isPageUnloading) {
                        const idx = cursor++;
                        if (idx >= missingParts.length) return;
                        const partNumber = missingParts[idx];
                        if (completedMap[partNumber]) continue;

                        const start = (partNumber - 1) * partSizeBytes;
                        const end = Math.min(file.size, start + partSizeBytes);
                        const chunk = file.slice(start, end);

                        let attempt = 0;
                        let offlineWaits = 0;
                        let forceRefreshUrl = false;
                        while (true) {
                            const ctrl = createAbortControlError(runner);
                            if (ctrl) throw ctrl;

                            if (!navigator.onLine && offlineWaits < 15) {
                                offlineWaits++;
                                emitProgress('Waiting for internet connection...');
                                await waitForOnlineOrDelay(4000, runner);
                                continue;
                            }

                            attempt++;
                            try {
                                const targetUrl = await getPartTargetUrl(partNumber, forceRefreshUrl);
                                forceRefreshUrl = false;
                                const uploaded = await uploadSinglePartXhr(targetUrl, chunk, isServerChunked, runner, (loaded) => {
                                    inFlightLoaded.set(partNumber, Math.min(chunk.size, loaded));
                                    emitProgress();
                                });
                                inFlightLoaded.delete(partNumber);
                                completedMap[partNumber] = { partNumber, eTag: uploaded.eTag, sizeBytes: chunk.size };
                                item.completedParts = completedMap;
                                item.lastActivityAt = new Date().toISOString();
                                await idbPut(item);
                                await confirmPartOnBackend(partNumber, uploaded.eTag, chunk.size);
                                emitProgress();
                                break;
                            } catch (err) {
                                inFlightLoaded.delete(partNumber);
                                emitProgress();

                                if (err.isUnload || err.isPause || err.isAbort) throw err;

                                if (!isServerChunked && isExpiredPresignedResponse(err.httpStatus, err.responseText) && attempt < MAX_PART_ATTEMPTS) {
                                    presignedUrlCache.delete(partNumber);
                                    forceRefreshUrl = true;
                                    await waitForOnlineOrDelay(400 * attempt, runner);
                                    continue;
                                }

                                if (!navigator.onLine && offlineWaits < 15) {
                                    offlineWaits++;
                                    emitProgress('Waiting for internet connection...');
                                    await waitForOnlineOrDelay(4000, runner);
                                    attempt = Math.max(0, attempt - 1);
                                    continue;
                                }

                                const nonRetryable = err.httpStatus && (err.httpStatus === 401 || err.httpStatus === 404 || err.httpStatus === 410);
                                if (nonRetryable || attempt >= MAX_PART_ATTEMPTS) throw err;
                                await waitForOnlineOrDelay(Math.min(10000, 800 * Math.pow(2, attempt - 1)), runner);
                            }
                        }
                    }
                }

                const workerCount = Math.max(1, Math.min(partConcurrency, missingParts.length));
                await Promise.all(Array.from({ length: workerCount }, () => worker()));

                if (runner.unloading || isPageUnloading) return { unloaded: true };
                if (runner.paused) {
                    item.state = STATES.PAUSED;
                    item.phaseLabel = null;
                    await idbPut(item);
                    renderAll();
                    notifySubscribers('paused', sessionId, item, item);
                    return { paused: true };
                }
                if (runner.cancelled) return { cancelled: true };

                const sortedParts = [];
                for (let p = 1; p <= totalParts; p++) {
                    if (!completedMap[p] || !completedMap[p].eTag) {
                        throw new Error('Part ' + p + ' has not completed yet.');
                    }
                    sortedParts.push({ partNumber: p, eTag: completedMap[p].eTag });
                }

                item.state = STATES.FINALIZING;
                item.finalizationPhase = 'COMPLETING_S3';
                item.completedParts = completedMap;
                item.uploadedBytes = item.declaredSize;
                await idbPut(item);
                emitProgress(getFinalizationPhaseLabel(item));

                const finalizeResp = await fetchJsonWithRetry(
                    '/api/files/multipart/' + encodeURIComponent(sessionId) + '/finalize',
                    { method: 'POST', body: JSON.stringify({ parts: sortedParts }) },
                    runner,
                    item,
                    'Waiting for connection to start finalization...',
                    'Could not initiate durable upload finalization'
                );
                const finalizeData = finalizeResp.data || {};
                if (!finalizeResp.ok) {
                    const err = new Error(formatHttpError(finalizeResp.status, finalizeData, 'Could not initiate upload finalization'));
                    err.httpStatus = finalizeResp.status;
                    throw err;
                }

                await applyServerStatusRecord(finalizeData, item.fileHandle || null);
                if (finalizeData.status === 'COMPLETED' && finalizeData.completedFileId != null) {
                    const fileObj = await finalizeCompletedClientState(finalizeData, item);
                    resolveItemWaiters(item.queueItemId, fileObj);
                    return fileObj;
                }

                activeRunners.delete(item.queueItemId);
                schedulePump();
                const completedFile = await monitorFinalizationStatus(item.queueItemId, sessionId);
                resolveItemWaiters(item.queueItemId, completedFile);
                return completedFile;
            } catch (err) {
                if (err && (err.isUnload || isPageUnloading)) return { unloaded: true };
                if (err && err.isPause) {
                    item.state = STATES.PAUSED;
                    item.phaseLabel = null;
                    await idbPut(item);
                    renderAll();
                    notifySubscribers('paused', item.sessionId || item.queueItemId, item, item);
                    return { paused: true };
                }
                if (err && err.isAbort) return { cancelled: true };

                item.state = STATES.FAILED_RETRYABLE;
                item.retryable = true;
                item.phaseLabel = null;
                item.errorMessage = (err && err.message) ? err.message : 'Upload interrupted. Click Retry to resume.';
                progressState.delete(item.queueItemId);
                await idbPut(item);
                if (item.sessionId && !(err && err.httpStatus === 413)) {
                    try {
                        await authFetch('/api/files/multipart/' + encodeURIComponent(item.sessionId) + '/pause', { method: 'POST' });
                    } catch (_) {}
                }
                renderAll();
                notifySubscribers('error', item.sessionId || item.queueItemId, item.errorMessage, item);
                if (typeof showToast === 'function') showToast(item.errorMessage, 'error');
                rejectItemWaiters(item.queueItemId, err || new Error(item.errorMessage));
                throw err;
            } finally {
                wakeRunnerWaiters(runner);
                activeRunners.delete(item.queueItemId);
                schedulePump();
            }
        });

        return lockResult && lockResult.file ? lockResult.file : lockResult;
    }

    function getFinalizationPhaseLabel(item) {
        if (!item) return 'Finalizing upload...';
        if (item.state === STATES.VERIFYING_INTEGRITY || item.finalizationPhase === 'VERIFYING_INTEGRITY') {
            return 'Verifying integrity...';
        }
        if (item.serverStatus === 'FAILED_RETRYABLE' || item.finalizationPhase === 'RETRY_PENDING') {
            return 'Recovering upload — retrying database finalization...';
        }
        if (item.finalizationPhase === 'SAVING_METADATA') return 'Saving to FileSphere...';
        if (item.finalizationPhase === 'RECOVERING') return 'Recovering upload...';
        return 'Finalizing upload...';
    }

    async function fetchPersistedFileDetails(completedFileId, fallbackStatus) {
        if (completedFileId != null) {
            try {
                const res = await authFetch('/api/files/' + encodeURIComponent(completedFileId));
                if (res.ok) {
                    const data = await res.json().catch(() => null);
                    if (data && data.id != null) return data;
                }
            } catch (_) {}
        }
        return {
            id: completedFileId,
            originalName: fallbackStatus ? fallbackStatus.filename : 'Uploaded file',
            size: fallbackStatus ? fallbackStatus.declaredSize : 0,
            contentType: fallbackStatus ? fallbackStatus.contentType : null
        };
    }

    async function finalizeCompletedClientState(statusObj, existingItem = null) {
        const sid = statusObj.sessionId;
        if (finalizedClientSessions.has(sid)) return null;
        finalizedClientSessions.add(sid);

        const targetItem = existingItem || findQueueItemBySessionId(sid);
        const completedFile = await fetchPersistedFileDetails(statusObj.completedFileId, statusObj);
        if (targetItem) {
            targetItem.state = STATES.COMPLETED;
            targetItem.serverStatus = 'COMPLETED';
            targetItem.uploadedBytes = completedFile.size || targetItem.declaredSize;
            targetItem.completedFileId = completedFile.id;
            targetItem.completedFile = completedFile;
            targetItem.checksum = completedFile.checksum || targetItem.checksum;
            targetItem.storageKey = targetItem.objectKey || ('file:' + completedFile.id);
            targetItem.phaseLabel = null;
            targetItem.errorMessage = null;
            progressState.delete(targetItem.queueItemId);
            itemMemoryFiles.delete(targetItem.queueItemId);
            await idbPut(targetItem);
            postBc({ type: 'completed', queueItemId: targetItem.queueItemId, file: completedFile });
        }
        retryFinalizeAt.delete(sid);
        renderAll();
        notifySubscribers('completed', sid, completedFile, targetItem);
        if (typeof showToast === 'function' && completedFile && completedFile.originalName) {
            showToast('Upload complete: ' + completedFile.originalName, 'success');
        }
        refreshUploadConfig();
        return completedFile;
    }

    function findQueueItemBySessionId(sessionId) {
        if (!sessionId) return null;
        if (queueItems.has(sessionId)) return queueItems.get(sessionId);
        for (const item of queueItems.values()) {
            if (item.sessionId === sessionId) return item;
        }
        return null;
    }

    function mapServerStatusToItemState(srv) {
        if (srv.status === 'COMPLETED' && srv.completedFileId != null) return STATES.COMPLETED;
        if (srv.status === 'COMPLETING') {
            return srv.finalizationPhase === 'VERIFYING_INTEGRITY'
                ? STATES.VERIFYING_INTEGRITY
                : STATES.FINALIZING;
        }
        if (srv.status === 'FAILED_RETRYABLE') return STATES.FAILED_RETRYABLE;
        if (srv.status === 'PAUSED') return STATES.PAUSED;
        if (srv.status === 'ABORTED') return STATES.CANCELLED;
        if (srv.status === 'FAILED' || srv.status === 'EXPIRED') return STATES.FAILED_RETRYABLE;
        const found = findQueueItemBySessionId(srv.sessionId);
        if (found && activeRunners.has(found.queueItemId)) return STATES.UPLOADING;
        if (found && found.state === STATES.PAUSED) return STATES.PAUSED;
        return STATES.QUEUED;
    }

    async function applyServerStatusRecord(srv, fallbackHandle = null) {
        const ownerId = getCurrentOwnerId();
        let existing = findQueueItemBySessionId(srv.sessionId) || {};
        const qid = existing.queueItemId || srv.sessionId;
        const completedMap = toPartMap(srv.completedParts || []);
        const mappedState = mapServerStatusToItemState(srv);
        const isFinalizingState = mappedState === STATES.FINALIZING || mappedState === STATES.VERIFYING_INTEGRITY || srv.status === 'FAILED_RETRYABLE';

        const merged = {
            ...existing,
            queueItemId: qid,
            sessionId: srv.sessionId,
            uploadId: srv.uploadId,
            objectKey: srv.objectKey,
            storageKey: srv.objectKey,
            uploadKind: 'MULTIPART',
            uploadMode: srv.uploadMode,
            targetFileId: srv.targetFileId,
            folderId: srv.folderId,
            filename: srv.filename,
            contentType: srv.contentType,
            declaredSize: srv.declaredSize,
            fileLastModified: srv.fileLastModified != null ? srv.fileLastModified : existing.fileLastModified,
            partSizeBytes: srv.partSizeBytes,
            totalParts: srv.totalParts,
            serverStatus: srv.status,
            state: mappedState,
            finalizationPhase: srv.finalizationPhase || existing.finalizationPhase || null,
            completedFileId: srv.completedFileId || existing.completedFileId || null,
            completedParts: Object.keys(completedMap).length > 0 ? completedMap : (existing.completedParts || {}),
            completedCount: Math.max(Object.keys(completedMap).length, existing.completedCount || 0),
            uploadedBytes: isFinalizingState
                ? srv.declaredSize
                : (srv.uploadedBytes != null ? srv.uploadedBytes : sumCompletedMapBytes(completedMap)),
            fileHandle: existing.fileHandle || fallbackHandle || null,
            ownerUserId: ownerId,
            needsFileSelection: false,
            permissionRequired: false,
            retryable: srv.status !== 'EXPIRED',
            phaseLabel: isFinalizingState ? getFinalizationPhaseLabel({ state: mappedState, finalizationPhase: srv.finalizationPhase, serverStatus: srv.status }) : existing.phaseLabel || null,
            createdAt: existing.createdAt || srv.createdAt || new Date().toISOString(),
            lastActivityAt: srv.lastActivityAt || existing.lastActivityAt,
            expiresAt: srv.expiresAt || existing.expiresAt,
            errorMessage: srv.status === 'FAILED_RETRYABLE' ? null : (srv.lastError || existing.errorMessage || null)
        };

        const hasFileSource = Boolean(itemMemoryFiles.get(qid) || merged.fileHandle);
        if (!hasFileSource && (merged.state === STATES.UPLOADING || merged.state === STATES.QUEUED || merged.state === STATES.PAUSED)) {
            merged.needsFileSelection = true;
        }
        queueItems.set(qid, merged);
        await idbPut(merged);
        return merged;
    }

    async function reconcileMissingActiveRecord(oldRec) {
        if (!oldRec.sessionId) {
            return oldRec;
        }
        const sid = oldRec.sessionId;
        try {
            const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sid));
            if (res.status === 404 || res.status === 410) {
                await idbDelete(oldRec.queueItemId);
                queueItems.delete(oldRec.queueItemId);
                progressState.delete(oldRec.queueItemId);
                return null;
            }
            if (!res.ok) {
                queueItems.set(oldRec.queueItemId, oldRec);
                return oldRec;
            }
            const statusData = await res.json();
            if (statusData.status === 'COMPLETED' && statusData.completedFileId != null) {
                await finalizeCompletedClientState(statusData, oldRec);
                return oldRec;
            }
            if (statusData.status === 'ABORTED' || statusData.status === 'EXPIRED' || statusData.status === 'FAILED') {
                oldRec.state = statusData.status === 'ABORTED' ? STATES.CANCELLED : STATES.FAILED_RETRYABLE;
                oldRec.serverStatus = statusData.status;
                oldRec.retryable = statusData.status !== 'ABORTED';
                oldRec.errorMessage = statusData.lastError || ('Upload ended with status ' + statusData.status);
                oldRec.phaseLabel = null;
                await idbPut(oldRec);
                queueItems.set(oldRec.queueItemId, oldRec);
                return oldRec;
            }
            return await applyServerStatusRecord(statusData, oldRec.fileHandle || null);
        } catch (_) {
            queueItems.set(oldRec.queueItemId, oldRec);
            return oldRec;
        }
    }

    async function triggerRecoveryFinalizeIfNeeded(itemRecord) {
        if (!itemRecord || !itemRecord.sessionId) return;
        const sid = itemRecord.sessionId;
        const now = Date.now();
        const nextAllowed = retryFinalizeAt.get(sid) || 0;
        if (now < nextAllowed || isPageUnloading) return;
        retryFinalizeAt.set(sid, now + 5000);
        try {
            const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sid) + '/finalize', {
                method: 'POST',
                body: JSON.stringify({})
            });
            if (res.ok) {
                const data = await res.json().catch(() => null);
                if (data && data.status === 'COMPLETED' && data.completedFileId != null) {
                    await finalizeCompletedClientState(data, itemRecord);
                } else if (data) {
                    await applyServerStatusRecord(data, itemRecord.fileHandle || null);
                    renderAll();
                }
            }
        } catch (_) {}
    }

    async function monitorFinalizationStatus(queueItemId, sessionId) {
        if (activeMonitors.has(queueItemId)) return activeMonitors.get(queueItemId);
        const monitorPromise = (async () => {
            try {
                while (!isPageUnloading) {
                    const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId));
                    if (res.ok) {
                        const data = await res.json();
                        if (data.status === 'COMPLETED' && data.completedFileId != null) {
                            return await finalizeCompletedClientState(data, queueItems.get(queueItemId));
                        }
                        if (data.status === 'ABORTED' || data.status === 'EXPIRED' || data.status === 'FAILED') {
                            const rec = queueItems.get(queueItemId);
                            if (rec) {
                                rec.state = data.status === 'ABORTED' ? STATES.CANCELLED : STATES.FAILED_RETRYABLE;
                                rec.errorMessage = data.lastError || ('Upload finalization ended with status ' + data.status);
                                await idbPut(rec);
                            }
                            renderAll();
                            throw new Error(data.lastError || ('Upload finalization ended with status ' + data.status));
                        }
                        const updated = await applyServerStatusRecord(data);
                        renderAll();
                        notifySubscribers('progress', sessionId, updated, updated);
                        if (updated.serverStatus === 'FAILED_RETRYABLE') {
                            await triggerRecoveryFinalizeIfNeeded(updated);
                        }
                    } else if (res.status === 404 || res.status === 410) {
                        await idbDelete(queueItemId);
                        queueItems.delete(queueItemId);
                        renderAll();
                        throw new Error('Upload session no longer exists.');
                    }
                    await waitForOnlineOrDelay(1500);
                }
                return { unloaded: true };
            } finally {
                activeMonitors.delete(queueItemId);
            }
        })();
        activeMonitors.set(queueItemId, monitorPromise);
        return monitorPromise;
    }

    async function refreshFromBackend({ autoResumeActive = false, pruneFinishedIfIdle = false } = {}) {
        if (typeof isLoggedIn === 'function' && !isLoggedIn()) return [];

        const ownerId = getCurrentOwnerId();
        if (ownerId == null) {
            queueItems.clear();
            itemMemoryFiles.clear();
            progressState.clear();
            lastLoadedOwnerId = null;
            renderAll();
            return [];
        }
        if (lastLoadedOwnerId != null && lastLoadedOwnerId !== ownerId) {
            queueItems.clear();
            itemMemoryFiles.clear();
            progressState.clear();
            startupPruned = false;
        }
        lastLoadedOwnerId = ownerId;

        const idbRecords = await idbGetAll();

        // Hydrate queueItems from IDB strictly scoped to current authenticated owner so items never leak across accounts.
        for (const rec of idbRecords) {
            if (rec && rec.queueItemId && rec.ownerUserId === ownerId) {
                if (!queueItems.has(rec.queueItemId)) {
                    const restored = { ...rec };
                    if (restored.state === STATES.UPLOADING && !activeRunners.has(restored.queueItemId)) {
                        const hasFileSource = Boolean(itemMemoryFiles.get(restored.queueItemId) || restored.fileHandle);
                        restored.state = hasFileSource ? STATES.QUEUED : STATES.PAUSED;
                        restored.needsFileSelection = !hasFileSource;
                    }
                    queueItems.set(restored.queueItemId, restored);
                }
            }
        }

        let serverSessions = [];
        try {
            const res = await authFetch('/api/files/multipart/active');
            if (res.ok) serverSessions = await res.json();
        } catch (_) {
            serverSessions = [];
        }

        const serverIds = new Set(serverSessions.map((s) => s.sessionId));
        for (const rec of Array.from(queueItems.values())) {
            if (rec.uploadKind === 'MULTIPART' && rec.sessionId && !serverIds.has(rec.sessionId)
                    && (ACTIVE_STATES.has(rec.state) || rec.state === STATES.FAILED_RETRYABLE)) {
                await reconcileMissingActiveRecord(rec);
            }
        }

        const retryRecoveryItems = [];
        for (const srv of serverSessions) {
            const merged = await applyServerStatusRecord(srv);
            if (merged.serverStatus === 'FAILED_RETRYABLE') {
                retryRecoveryItems.push(merged);
            }
        }

        if (pruneFinishedIfIdle && !startupPruned) {
            startupPruned = true;
            const summary = getQueueSummary();
            if (summary.remaining === 0 && summary.failed === 0 && summary.total > 0) {
                for (const item of Array.from(queueItems.values())) {
                    if (item.state === STATES.COMPLETED || item.state === STATES.CANCELLED) {
                        queueItems.delete(item.queueItemId);
                        await idbDelete(item.queueItemId);
                    }
                }
            }
        }

        renderAll();
        notifySubscribers('synced', null, getQueueItems(), null);

        for (const rec of retryRecoveryItems) {
            triggerRecoveryFinalizeIfNeeded(rec).catch(() => {});
        }
        if (autoResumeActive) {
            pumpQueue().catch(() => {});
        }
        return getQueueItems();
    }

    async function enqueueFiles(entries, { folderId = null, targetFileId = null, forceMultipart = false } = {}) {
        const cfg = await refreshUploadConfig();
        const ownerId = getCurrentOwnerId();
        const inputEntries = (Array.isArray(entries) ? entries : [entries])
            .map((e) => (e && e.file ? { file: e.file, fileHandle: e.fileHandle || null } : { file: e, fileHandle: null }))
            .filter((e) => e.file);

        const evaluated = evaluateFilesBatch(inputEntries, cfg, 0);
        const createdItems = [];
        const skippedDuplicates = [];

        for (const evalItem of evaluated) {
            const file = evalItem.file;
            const dup = findDuplicateActiveQueueItem(file, folderId, targetFileId);
            if (dup) {
                skippedDuplicates.push(dup);
                continue;
            }

            const qid = makeUuid();
            const isMultipart = forceMultipart || evalItem.uploadKind === 'MULTIPART';
            const rec = {
                queueItemId: qid,
                sessionId: null,
                uploadKind: isMultipart ? 'MULTIPART' : 'STANDARD',
                folderId: targetFileId ? null : (folderId || null),
                targetFileId: targetFileId || null,
                filename: file.name,
                contentType: inferUploadContentType(file),
                declaredSize: file.size,
                fileLastModified: file.lastModified,
                partSizeBytes: isMultipart ? (cfg.partSizeBytes || DEFAULT_CONFIG.partSizeBytes) : file.size,
                totalParts: isMultipart ? Math.max(1, Math.ceil(file.size / (cfg.partSizeBytes || DEFAULT_CONFIG.partSizeBytes))) : 1,
                completedParts: {},
                completedCount: 0,
                uploadedBytes: 0,
                state: evalItem.valid ? STATES.QUEUED : STATES.FAILED_RETRYABLE,
                retryable: evalItem.retryable,
                errorMessage: evalItem.reason || null,
                phaseLabel: null,
                fileHandle: evalItem.fileHandle || null,
                ownerUserId: ownerId,
                needsFileSelection: false,
                permissionRequired: false,
                checksum: null,
                storageKey: null,
                createdAt: new Date().toISOString()
            };

            itemMemoryFiles.set(qid, file);
            queueItems.set(qid, rec);
            await idbPut(rec);
            createdItems.push(rec);
        }

        renderAll();
        notifySubscribers('queueUpdated', null, createdItems, null);
        schedulePump();

        return {
            createdItems,
            skippedDuplicates,
            validCount: createdItems.filter((i) => i.state === STATES.QUEUED).length,
            failedCount: createdItems.filter((i) => i.state === STATES.FAILED_RETRYABLE).length
        };
    }

    async function startMultipartUpload(file, { fileHandle = null, folderId = null, targetFileId = null } = {}) {
        const res = await enqueueFiles([{ file, fileHandle }], { folderId, targetFileId, forceMultipart: true });
        const target = res.createdItems[0] || res.skippedDuplicates[0];
        if (!target) {
            throw new Error('Could not queue upload.');
        }
        if (target.state === STATES.FAILED_RETRYABLE && target.errorMessage) {
            throw new Error(target.errorMessage);
        }
        return waitForQueueItemCompletion(target.queueItemId);
    }

    async function pauseItem(queueItemId) {
        const item = queueItems.get(queueItemId) || findQueueItemBySessionId(queueItemId);
        if (!item) return;

        const runner = activeRunners.get(item.queueItemId);
        if (runner) {
            runner.paused = true;
            wakeRunnerWaiters(runner);
            runner.activeXhrs.forEach((xhr) => {
                try { xhr.abort(); } catch (_) {}
            });
        }
        item.state = STATES.PAUSED;
        item.phaseLabel = null;
        if (item.sessionId) {
            try {
                const res = await authFetch('/api/files/multipart/' + encodeURIComponent(item.sessionId) + '/pause', { method: 'POST' });
                if (res.ok) {
                    const updated = await res.json();
                    item.uploadedBytes = updated.uploadedBytes != null ? updated.uploadedBytes : item.uploadedBytes;
                    item.completedParts = toPartMap(updated.completedParts || item.completedParts || {});
                    item.completedCount = Object.keys(item.completedParts).length;
                }
            } catch (_) {}
        }
        await idbPut(item);
        postBc({ type: 'updated', queueItemId: item.queueItemId });
        renderAll();
        notifySubscribers('paused', item.sessionId || item.queueItemId, item, item);
        schedulePump();
    }

    async function resumeItem(queueItemId, options = {}) {
        const allowPrompt = options.allowPrompt !== false;
        const explicitFile = options.file || null;
        const item = queueItems.get(queueItemId) || findQueueItemBySessionId(queueItemId);
        if (!item) return null;

        if (explicitFile) {
            const mismatch = verifyMatchingFile(explicitFile, item);
            if (mismatch) {
                item.errorMessage = mismatch;
                renderAll();
                if (typeof showToast === 'function') showToast(mismatch, 'error');
                return null;
            }
            itemMemoryFiles.set(item.queueItemId, explicitFile);
            item.needsFileSelection = false;
            item.permissionRequired = false;
        } else {
            const file = await ensureFileForItem(item, { allowPrompt });
            if (!file) return null;
        }

        if (item.serverStatus === 'COMPLETING' || item.serverStatus === 'FAILED_RETRYABLE') {
            item.state = STATES.FINALIZING;
            await idbPut(item);
            renderAll();
            await triggerRecoveryFinalizeIfNeeded(item);
            return item;
        }

        item.state = STATES.QUEUED;
        item.errorMessage = null;
        item.phaseLabel = null;
        item.needsFileSelection = false;
        item.permissionRequired = false;
        await idbPut(item);
        renderAll();
        notifySubscribers('updated', item.sessionId || item.queueItemId, item, item);
        schedulePump();
        return item;
    }

    async function retryItem(queueItemId, options = {}) {
        const item = queueItems.get(queueItemId) || findQueueItemBySessionId(queueItemId);
        if (!item) return;

        if (item.sessionId && (item.serverStatus === 'FAILED_RETRYABLE' || item.serverStatus === 'COMPLETING')) {
            retryFinalizeAt.delete(item.sessionId);
            item.state = STATES.FINALIZING;
            item.errorMessage = null;
            await idbPut(item);
            renderAll();
            await triggerRecoveryFinalizeIfNeeded(item);
            return;
        }

        const cfg = await refreshUploadConfig();
        const file = itemMemoryFiles.get(item.queueItemId);
        if (file) {
            const basic = validateFileBasic(file, cfg);
            if (!basic.valid) {
                item.errorMessage = basic.reason;
                item.retryable = false;
                await idbPut(item);
                renderAll();
                return;
            }
            const avail = getProjectedAvailableQuota(cfg, item.queueItemId);
            if (cfg.storageQuotaBytes > 0 && file.size > avail) {
                item.errorMessage = 'Still exceeds remaining quota (' + fmtBytes(avail) + ' available). Free space and retry.';
                item.retryable = true;
                await idbPut(item);
                renderAll();
                if (typeof showToast === 'function') showToast(item.errorMessage, 'error');
                return;
            }
        }
        await resumeItem(item.queueItemId, { allowPrompt: options.allowPrompt !== false });
    }

    async function cancelUploadImmediate(queueItemId) {
        const item = queueItems.get(queueItemId) || findQueueItemBySessionId(queueItemId);
        if (!item) return;

        const runner = activeRunners.get(item.queueItemId);
        if (runner) {
            runner.cancelled = true;
            wakeRunnerWaiters(runner);
            runner.activeXhrs.forEach((xhr) => {
                try { xhr.abort(); } catch (_) {}
            });
            activeRunners.delete(item.queueItemId);
        }

        if (item.sessionId) {
            try {
                await authFetch('/api/files/multipart/' + encodeURIComponent(item.sessionId), { method: 'DELETE' });
            } catch (_) {}
        }

        item.state = STATES.CANCELLED;
        item.phaseLabel = null;
        item.errorMessage = null;
        itemMemoryFiles.delete(item.queueItemId);
        progressState.delete(item.queueItemId);
        await idbPut(item);
        postBc({ type: 'removed', queueItemId: item.queueItemId });
        renderAll();
        notifySubscribers('cancelled', item.sessionId || item.queueItemId, null, item);
        rejectItemWaiters(item.queueItemId, new Error('Upload cancelled by user.'));
        if (typeof showToast === 'function') showToast('Cancelled "' + item.filename + '".', 'info');
        refreshUploadConfig();
        schedulePump();
    }

    async function confirmAndCancelUpload(queueItemId, skipConfirm = false) {
        const item = queueItems.get(queueItemId) || findQueueItemBySessionId(queueItemId);
        const name = item ? item.filename : 'this upload';
        if (!skipConfirm && typeof fsOpenModal === 'function') {
            return new Promise((resolve) => {
                fsOpenModal({
                    title: 'Cancel Upload',
                    confirmText: 'Cancel Upload',
                    confirmClass: 'small btn-delete',
                    cancelText: 'Keep Upload',
                    buildBody: (body) => {
                        body.appendChild(fsEl('p', {
                            text: 'Cancel "' + name + '"? Uploaded parts will be cleaned up and any quota reservation will be released.'
                        }));
                    },
                    onConfirm: async () => {
                        await cancelUploadImmediate(queueItemId);
                        resolve(true);
                        return true;
                    }
                });
            });
        }
        return cancelUploadImmediate(queueItemId);
    }

    async function removeQueueItem(queueItemId) {
        const item = queueItems.get(queueItemId);
        if (!item || ACTIVE_STATES.has(item.state)) return;
        queueItems.delete(queueItemId);
        progressState.delete(queueItemId);
        itemMemoryFiles.delete(queueItemId);
        await idbDelete(queueItemId);
        renderAll();
        notifySubscribers('queueUpdated', queueItemId, null, null);
    }

    async function clearFinishedItems() {
        for (const item of Array.from(queueItems.values())) {
            if (item.state === STATES.COMPLETED || item.state === STATES.CANCELLED) {
                queueItems.delete(item.queueItemId);
                progressState.delete(item.queueItemId);
                itemMemoryFiles.delete(item.queueItemId);
                await idbDelete(item.queueItemId);
            }
        }
        renderAll();
        notifySubscribers('queueUpdated', null, null, null);
    }

    async function retryAllFailed() {
        const failed = Array.from(queueItems.values()).filter((i) => i.state === STATES.FAILED_RETRYABLE && i.retryable !== false);
        for (const item of failed) {
            await retryItem(item.queueItemId, { allowPrompt: false });
        }
    }

    function getQueueItems() {
        return Array.from(queueItems.values()).sort((a, b) =>
            String(a.createdAt || '').localeCompare(String(b.createdAt || ''))
        );
    }

    function getQueueSummary() {
        const items = getQueueItems();
        let completed = 0;
        let failed = 0;
        let cancelled = 0;
        let remaining = 0;
        let totalBytes = 0;
        let uploadedBytes = 0;

        items.forEach((item) => {
            const size = Number(item.declaredSize) || 0;
            if (item.state === STATES.COMPLETED) {
                completed++;
                totalBytes += size;
                uploadedBytes += size;
            } else if (item.state === STATES.FAILED_RETRYABLE) {
                failed++;
                totalBytes += size;
                uploadedBytes += Math.min(size, Number(item.uploadedBytes) || 0);
            } else if (item.state === STATES.CANCELLED) {
                cancelled++;
            } else {
                remaining++;
                totalBytes += size;
                uploadedBytes += Math.min(size, Number(item.uploadedBytes) || 0);
            }
        });

        const pct = totalBytes > 0
            ? (remaining === 0 && completed > 0 && failed === 0 ? 100 : Math.min(99, Math.round((uploadedBytes / totalBytes) * 100)))
            : 0;
        return {
            total: items.length,
            completed,
            failed,
            cancelled,
            remaining,
            totalBytes,
            uploadedBytes,
            pct
        };
    }

    function getStatusBadge(item) {
        if (item.state === STATES.COMPLETED) return { text: 'Completed', cls: 'success' };
        if (item.state === STATES.CANCELLED) return { text: 'Cancelled', cls: 'muted' };
        if (item.state === STATES.FAILED_RETRYABLE) {
            if (item.serverStatus === 'FAILED_RETRYABLE') return { text: 'Recovering upload', cls: 'amber' };
            return { text: item.retryable === false ? 'Failed' : 'Failed (Retryable)', cls: 'danger' };
        }
        if (item.state === STATES.VERIFYING_INTEGRITY) return { text: 'Verifying integrity', cls: 'teal' };
        if (item.state === STATES.FINALIZING) {
            if (item.finalizationPhase === 'SAVING_METADATA') return { text: 'Saving to FileSphere', cls: 'teal' };
            if (item.finalizationPhase === 'RECOVERING') return { text: 'Recovering upload', cls: 'amber' };
            return { text: 'Finalizing', cls: 'teal' };
        }
        if (item.permissionRequired) return { text: 'Permission Needed', cls: 'amber' };
        if (item.needsFileSelection) return { text: 'Resume Ready', cls: 'amber' };
        if (item.state === STATES.PAUSED) return { text: 'Paused', cls: 'amber' };
        if (item.state === STATES.UPLOADING) return { text: 'Uploading', cls: 'teal' };
        return { text: 'Queued', cls: 'teal' };
    }

    function buildQueueCard(item, { compact = false } = {}) {
        const card = fsEl('div', { className: compact ? 'fs-upload-item' : 'queue-item-card' });
        card.dataset.queueItemId = item.queueItemId;
        if (item.sessionId) card.dataset.sessionId = item.sessionId;

        const top = fsEl('div', { className: 'fs-upload-item-top' });
        const nameGroup = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', minWidth: '0', flex: '1' } });
        const metaBadge = fileTypeBadgeMeta(item.filename, item.contentType);
        nameGroup.appendChild(fsEl('span', { className: 'file-type-badge ' + metaBadge.cls, text: metaBadge.label }));
        nameGroup.appendChild(fsEl('span', { className: 'fs-upload-item-name', text: item.filename, title: item.filename }));
        top.appendChild(nameGroup);

        const badge = getStatusBadge(item);
        top.appendChild(fsEl('span', { className: 'badge ' + badge.cls, text: badge.text, style: { marginRight: '0', flexShrink: '0' } }));
        card.appendChild(top);

        const total = Math.max(1, Number(item.declaredSize) || 1);
        const uploaded = item.state === STATES.COMPLETED ? total : Math.min(total, Math.max(0, Number(item.uploadedBytes) || 0));
        let pct = 0;
        if (item.state === STATES.COMPLETED) pct = 100;
        else if (item.state === STATES.FINALIZING || item.state === STATES.VERIFYING_INTEGRITY) pct = 99;
        else if (item.state === STATES.CANCELLED) pct = 0;
        else pct = Math.min(99, Math.round((uploaded / total) * 100));

        const barOuter = fsEl('div', { className: 'bar-outer', style: { marginTop: '6px' } });
        const barInner = fsEl('div', { className: 'bar-inner' });
        barInner.style.width = pct + '%';
        barOuter.appendChild(barInner);
        card.appendChild(barOuter);

        const prog = progressState.get(item.queueItemId) || {};
        const partBits = item.uploadKind === 'MULTIPART' && item.totalParts
            ? ' • Part ' + (item.completedParts ? Object.keys(item.completedParts).length : (item.completedCount || 0)) + '/' + item.totalParts
            : '';
        card.appendChild(fsEl('div', {
            className: 'fs-upload-item-meta',
            text: fmtBytes(uploaded) + ' / ' + fmtBytes(total) + ' (' + pct + '%)' + partBits
        }));

        const subBits = [];
        if (item.phaseLabel) {
            subBits.push(item.phaseLabel);
        } else if (item.state === STATES.UPLOADING) {
            subBits.push(formatRate(prog.speedBps));
            const eta = formatEta(prog.etaSeconds);
            if (eta) subBits.push(eta);
        } else if (item.state === STATES.QUEUED) {
            subBits.push(item.needsFileSelection ? 'Select original file to start' : 'Waiting for available upload slot');
        } else if (item.state === STATES.PAUSED) {
            subBits.push('Paused — uploaded progress preserved');
        } else if (item.state === STATES.COMPLETED) {
            const doneBits = ['Verified in FileSphere'];
            if (item.checksum) doneBits.push('SHA-256 ' + item.checksum.slice(0, 12) + '...');
            subBits.push(doneBits.join(' • '));
        }
        if (item.permissionRequired) {
            subBits.push('Grant file access or re-select file');
        } else if (item.needsFileSelection && ACTIVE_STATES.has(item.state)) {
            subBits.push('Select "' + item.filename + '" to resume');
        }
        if (subBits.length > 0) {
            card.appendChild(fsEl('div', { className: 'fs-upload-item-sub', text: subBits.join(' • ') }));
        }

        if (item.errorMessage) {
            card.appendChild(fsEl('div', { className: 'fs-upload-item-err', text: item.errorMessage }));
        }

        const actions = fsEl('div', { className: 'fs-upload-item-actions' });
        const isFinalizing = item.state === STATES.FINALIZING || item.state === STATES.VERIFYING_INTEGRITY;
        const isTerminal = item.state === STATES.COMPLETED || item.state === STATES.CANCELLED;

        if (item.state === STATES.FAILED_RETRYABLE) {
            if (item.retryable !== false) {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-primary fs-queue-retry',
                    text: item.serverStatus === 'FAILED_RETRYABLE' ? 'Retry Finalize' : 'Retry',
                    onClick: () => retryItem(item.queueItemId, { allowPrompt: true }).catch(() => {})
                }));
            }
            actions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-secondary fs-queue-remove',
                text: item.sessionId ? 'Cancel' : 'Remove',
                onClick: () => item.sessionId ? confirmAndCancelUpload(item.queueItemId, false) : removeQueueItem(item.queueItemId)
            }));
        } else if (item.state === STATES.UPLOADING || item.state === STATES.QUEUED) {
            if (!item.needsFileSelection && !item.permissionRequired) {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-secondary fs-queue-pause',
                    text: 'Pause',
                    onClick: () => pauseItem(item.queueItemId)
                }));
            } else {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-primary fs-queue-resume',
                    text: item.permissionRequired ? 'Grant Access' : 'Select File to Resume',
                    onClick: () => resumeItem(item.queueItemId, { allowPrompt: true }).catch(() => {})
                }));
            }
            actions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-delete fs-queue-cancel',
                text: 'Cancel',
                onClick: () => confirmAndCancelUpload(item.queueItemId, false)
            }));
        } else if (item.state === STATES.PAUSED) {
            actions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-primary fs-queue-resume',
                text: item.permissionRequired ? 'Grant Access' : (item.needsFileSelection ? 'Select File to Resume' : 'Resume'),
                onClick: () => resumeItem(item.queueItemId, { allowPrompt: true }).catch(() => {})
            }));
            actions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-delete fs-queue-cancel',
                text: 'Cancel',
                onClick: () => confirmAndCancelUpload(item.queueItemId, false)
            }));
        } else if (isTerminal) {
            actions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-secondary fs-queue-remove',
                text: 'Dismiss',
                onClick: () => removeQueueItem(item.queueItemId)
            }));
        }

        if (!isFinalizing && actions.childNodes.length > 0) {
            card.appendChild(actions);
        }
        return card;
    }

    function ensureDockElement() {
        if (dockRoot && document.body.contains(dockRoot)) return dockRoot;
        dockRoot = document.getElementById('fs-upload-dock');
        if (!dockRoot) {
            dockRoot = document.createElement('section');
            dockRoot.id = 'fs-upload-dock';
            dockRoot.className = 'fs-upload-dock hidden';
            dockRoot.setAttribute('aria-label', 'Active and resumable uploads');
            document.body.appendChild(dockRoot);
        }
        return dockRoot;
    }

    function renderDock() {
        if (typeof fsClear !== 'function' || typeof fsEl !== 'function') return;
        const root = ensureDockElement();
        const items = getQueueItems();
        if (items.length === 0) {
            root.classList.add('hidden');
            fsClear(root);
            return;
        }

        const summary = getQueueSummary();
        const onFilesPage = Boolean(document.getElementById('upload-queue-center'));
        if (summary.remaining === 0 && summary.failed === 0 && onFilesPage) {
            // Let the in-page Upload Queue Center display the final completion summary on My Files without overlapping.
            root.classList.add('hidden');
            fsClear(root);
            return;
        }

        root.classList.remove('hidden');
        fsClear(root);

        const header = fsEl('div', { className: 'fs-upload-dock-header' });
        const titleText = summary.remaining > 0
            ? 'Uploads (' + summary.completed + '/' + summary.total + ' done)'
            : (summary.failed > 0 ? 'Uploads (' + summary.failed + ' failed)' : 'Uploads complete (' + summary.completed + ')');
        header.appendChild(fsEl('span', { className: 'fs-upload-dock-title', text: titleText }));

        const hdrActions = fsEl('div', { style: { display: 'flex', gap: '6px', alignItems: 'center' } });
        if (summary.remaining === 0) {
            hdrActions.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-secondary',
                text: 'Clear',
                onClick: () => clearFinishedItems()
            }));
        }
        hdrActions.appendChild(fsEl('button', {
            type: 'button',
            className: 'small btn-secondary',
            text: dockExpanded ? 'Minimize' : 'Expand',
            onClick: () => {
                dockExpanded = !dockExpanded;
                localStorage.setItem(DOCK_EXPANDED_KEY, String(dockExpanded));
                renderDock();
            }
        }));
        header.appendChild(hdrActions);
        root.appendChild(header);

        const agg = fsEl('div', { className: 'fs-dock-aggregate' });
        agg.appendChild(fsEl('div', {
            className: 'fs-upload-item-meta',
            text: fmtBytes(summary.uploadedBytes) + ' / ' + fmtBytes(summary.totalBytes) + ' (' + summary.pct + '%) • Remaining: ' + summary.remaining
        }));
        const barOuter = fsEl('div', { className: 'bar-outer', style: { marginTop: '5px', marginBottom: '8px' } });
        const barInner = fsEl('div', { className: 'bar-inner' });
        barInner.style.width = summary.pct + '%';
        barOuter.appendChild(barInner);
        agg.appendChild(barOuter);
        root.appendChild(agg);

        if (dockExpanded) {
            const list = fsEl('div', { className: 'fs-upload-dock-list' });
            items.forEach((item) => list.appendChild(buildQueueCard(item, { compact: true })));
            root.appendChild(list);
        }
    }

    function renderQueueCenter() {
        const panel = document.getElementById('upload-queue-center');
        if (!panel || typeof fsClear !== 'function' || typeof fsEl !== 'function') return;

        const items = getQueueItems();
        if (items.length === 0) {
            panel.classList.add('hidden');
            fsClear(panel);
            return;
        }

        panel.classList.remove('hidden');
        fsClear(panel);

        const summary = getQueueSummary();
        const header = fsEl('div', { className: 'queue-center-header' });
        const titleWrap = fsEl('div');
        titleWrap.appendChild(fsEl('div', { className: 'queue-center-title', text: 'Upload Queue Center' }));
        titleWrap.appendChild(fsEl('div', {
            className: 'queue-center-counters',
            text: 'Total: ' + summary.total +
                ' • Completed: ' + summary.completed +
                ' • Remaining: ' + summary.remaining +
                ' • Failed: ' + summary.failed +
                ' • Cancelled: ' + summary.cancelled
        }));
        header.appendChild(titleWrap);

        const ctrlWrap = fsEl('div', { className: 'queue-center-controls' });
        if (summary.failed > 0) {
            ctrlWrap.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-primary',
                text: 'Retry failed (' + summary.failed + ')',
                onClick: () => retryAllFailed()
            }));
        }
        if (summary.completed > 0 || summary.cancelled > 0) {
            ctrlWrap.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-secondary',
                id: 'clear-finished-queue-btn',
                text: 'Clear finished',
                onClick: () => clearFinishedItems()
            }));
        }
        header.appendChild(ctrlWrap);
        panel.appendChild(header);

        const aggWrap = fsEl('div', { className: 'queue-aggregate-progress' });
        const aggMeta = fsEl('div', { className: 'upload-progress-meta' });
        aggMeta.appendChild(fsEl('span', {
            text: 'Combined progress: ' + fmtBytes(summary.uploadedBytes) + ' / ' + fmtBytes(summary.totalBytes)
        }));
        aggMeta.appendChild(fsEl('span', { text: summary.pct + '%' }));
        aggWrap.appendChild(aggMeta);
        const barOuter = fsEl('div', { className: 'bar-outer' });
        const barInner = fsEl('div', { className: 'bar-inner' });
        barInner.style.width = summary.pct + '%';
        barOuter.appendChild(barInner);
        aggWrap.appendChild(barOuter);
        panel.appendChild(aggWrap);

        if (summary.remaining === 0) {
            const summaryTone = summary.failed > 0 ? 'error' : 'success';
            const doneNotice = fsEl('div', {
                className: 'queue-summary-banner ' + summaryTone,
                text: 'Summary: ' + summary.completed + ' completed, ' + summary.failed + ' failed, ' + summary.cancelled + ' cancelled.'
            });
            panel.appendChild(doneNotice);
        }

        const list = fsEl('div', { className: 'queue-items-grid' });
        items.forEach((item) => list.appendChild(buildQueueCard(item, { compact: false })));
        panel.appendChild(list);
    }

    function renderAll() {
        renderDock();
        renderQueueCenter();
    }

    function initDock() {
        if (initStarted) {
            renderAll();
            return;
        }
        initStarted = true;
        if (typeof isLoggedIn === 'function' && !isLoggedIn()) return;

        ensureDockElement();
        refreshUploadConfig().catch(() => {});
        refreshFromBackend({ autoResumeActive: true, pruneFinishedIfIdle: true });

        window.addEventListener('online', () => {
            if (typeof isLoggedIn === 'function' && isLoggedIn()) {
                refreshFromBackend({ autoResumeActive: true });
            }
        });

        if (!pollTimer) {
            pollTimer = setInterval(() => {
                if (typeof isLoggedIn === 'function' && !isLoggedIn()) return;
                const items = getQueueItems();
                const hasFinalizing = items.some((i) =>
                    i.state === STATES.FINALIZING || i.state === STATES.VERIFYING_INTEGRITY || i.serverStatus === 'FAILED_RETRYABLE'
                );
                if (hasFinalizing || (items.some((i) => i.uploadKind === 'MULTIPART' && ACTIVE_STATES.has(i.state)) && activeRunners.size === 0)) {
                    refreshFromBackend({ autoResumeActive: false });
                }
            }, 1800);
        }
    }

    window.FileSphereUploadManager = {
        STATES,
        initDock,
        refreshUploadConfig,
        getUploadConfig: () => ({ ...uploadConfig }),
        getAllowedExtensions,
        shouldUseMultipart,
        evaluateFilesBatch,
        getProjectedAvailableQuota,
        enqueueFiles,
        startMultipartUpload,
        pauseUpload: pauseItem,
        pauseItem,
        resumeUpload: resumeItem,
        resumeItem,
        retryItem,
        retryAllFailed,
        cancelUpload: confirmAndCancelUpload,
        cancelItem: confirmAndCancelUpload,
        removeQueueItem,
        clearFinishedItems,
        refreshFromBackend,
        subscribe,
        getActiveSessions: () => getQueueItems().filter((i) => ACTIVE_STATES.has(i.state) || i.state === STATES.FAILED_RETRYABLE),
        getQueueItems,
        getQueueSummary,
        getSessionProgress: (id) => {
            const item = queueItems.get(id) || findQueueItemBySessionId(id);
            return item ? (progressState.get(item.queueItemId) || null) : null;
        },
        isRunningLocally: (id) => {
            const item = queueItems.get(id) || findQueueItemBySessionId(id);
            return item ? activeRunners.has(item.queueItemId) : false;
        },
        verifyMatchingFile,
        formatRate,
        formatEta
    };
})(window);
