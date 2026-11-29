// Shared navigation-independent, resumable multipart upload manager for FileSphere.
// Persists lightweight session state + FileSystemFileHandle (when available) in IndexedDB,
// coordinates concurrent tabs via Web Locks + BroadcastChannel, and reconciles with
// backend S3 ListParts state across navigation, refreshes, and browser restarts.

(function (window) {
    'use strict';

    const IDB_NAME = 'filesphere_uploads_v1';
    const IDB_STORE = 'sessions';
    const BROADCAST_NAME = 'filesphere_uploads_bc';
    const CONCURRENCY = 3;
    const URL_BATCH_SIZE = 20;
    const MAX_PART_ATTEMPTS = 4;

    let dbPromise = null;
    let isPageUnloading = false;
    let initStarted = false;
    let dockRoot = null;
    let pollTimer = null;

    const sessionMemoryFiles = new Map(); // sessionId -> File
    const activeRunners = new Map();      // sessionId -> { paused, cancelled, activeXhrs, session }
    const cachedSessions = new Map();     // sessionId -> merged session record for rendering
    const progressState = new Map();      // sessionId -> { speedBps, etaSeconds, inFlightBytes }
    const activeMonitors = new Map();     // sessionId -> Promise resolving on terminal backend state
    const retryFinalizeAt = new Map();    // sessionId -> timestamp ms for next auto-recovery POST /finalize
    const finalizedClientSessions = new Set(); // client-side idempotency for completion notifications
    const subscribers = new Set();        // listener callbacks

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
            if (!msg || !msg.sessionId) return;
            if (msg.type === 'progress') {
                const existing = cachedSessions.get(msg.sessionId);
                if (existing) {
                    existing.uploadedBytes = msg.uploadedBytes;
                    existing.status = msg.status || existing.status;
                    existing.completedCount = msg.completedCount;
                    progressState.set(msg.sessionId, {
                        speedBps: msg.speedBps || 0,
                        etaSeconds: msg.etaSeconds != null ? msg.etaSeconds : -1,
                        inFlightBytes: msg.inFlightBytes || 0
                    });
                    renderDock();
                    notifySubscribers(msg.sessionId);
                } else {
                    refreshFromBackend();
                }
            } else if (msg.type === 'removed') {
                cachedSessions.delete(msg.sessionId);
                progressState.delete(msg.sessionId);
                renderDock();
                notifySubscribers(msg.sessionId, 'removed');
            } else if (msg.type === 'completed') {
                cachedSessions.delete(msg.sessionId);
                progressState.delete(msg.sessionId);
                renderDock();
                notifySubscribers(msg.sessionId, 'completed', msg.file);
            } else if (msg.type === 'updated') {
                refreshFromBackend();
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

    function notifySubscribers(sessionId, eventType = 'update', data = null) {
        subscribers.forEach((fn) => {
            try { fn(eventType, sessionId, data, cachedSessions.get(sessionId)); } catch (_) {}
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
                    db.createObjectStore(IDB_STORE, { keyPath: 'sessionId' });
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

    async function idbGet(sessionId) {
        const db = await openDb();
        if (!db) return null;
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readonly');
                const req = tx.objectStore(IDB_STORE).get(sessionId);
                req.onsuccess = () => resolve(req.result || null);
                req.onerror = () => resolve(null);
            } catch (_) {
                resolve(null);
            }
        });
    }

    async function idbPut(record) {
        const db = await openDb();
        if (!db) return;
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readwrite');
                tx.objectStore(IDB_STORE).put(record);
                tx.oncomplete = () => resolve();
                tx.onerror = () => resolve();
            } catch (_) {
                resolve();
            }
        });
    }

    async function idbDelete(sessionId) {
        const db = await openDb();
        if (!db) return;
        return new Promise((resolve) => {
            try {
                const tx = db.transaction(IDB_STORE, 'readwrite');
                tx.objectStore(IDB_STORE).delete(sessionId);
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
        if (status === 401) return serverMsg || 'Your session has expired. Please sign in again.';
        if (status === 413) return serverMsg || 'Upload rejected (HTTP 413): file exceeds size limit or storage quota.';
        if (status === 409) return serverMsg || 'This file already exists in your workspace.';
        if (status === 410) return serverMsg || 'Upload session expired or was cancelled.';
        if (status === 400 || status === 403 || status === 404) return serverMsg || (fallbackPrefix + ' (HTTP ' + status + ').');
        return serverMsg || (fallbackPrefix + ' (HTTP ' + status + ').');
    }

    function inferUploadContentType(file) {
        if (file && file.type) return file.type;
        const name = file && file.name ? file.name : '';
        const dot = name.lastIndexOf('.');
        const ext = dot >= 0 ? name.slice(dot + 1).trim().toLowerCase() : '';
        if (ext === 'mkv') return 'video/x-matroska';
        if (ext === 'mp4') return 'video/mp4';
        if (ext === 'mov') return 'video/quicktime';
        if (ext === 'avi') return 'video/x-msvideo';
        if (ext === 'webm') return 'video/webm';
        return '';
    }

    function formatRate(bytesPerSec) {
        if (!Number.isFinite(bytesPerSec) || bytesPerSec <= 0) return 'Calculating speed...';
        return (typeof fsFormatSize === 'function' ? fsFormatSize(bytesPerSec) : Math.round(bytesPerSec) + ' B') + '/s';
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

    function fmtBytes(n) {
        return typeof fsFormatSize === 'function' ? fsFormatSize(n) : String(n) + ' B';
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

    function verifyMatchingFile(file, session) {
        if (!file || !session) return 'No file selected.';
        if (file.name !== session.filename) {
            return 'Selected file "' + file.name + '" does not match active upload "' + session.filename + '". Please choose the exact original file.';
        }
        if (file.size !== session.declaredSize) {
            return 'Selected file size (' + fmtBytes(file.size) + ') does not match active upload size (' + fmtBytes(session.declaredSize) + '). Please choose the exact original file.';
        }
        if (session.fileLastModified != null && Number.isFinite(Number(session.fileLastModified))
                && file.lastModified !== Number(session.fileLastModified)) {
            return 'Selected file timestamp does not match the original file started for "' + session.filename + '". Please select the exact unmodified file.';
        }
        return null;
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
                if (e.lengthComputable && onLoaded) {
                    onLoaded(e.loaded);
                }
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
                if (runner.unloading || isPageUnloading) {
                    reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                } else if (runner.paused) {
                    reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                } else if (runner.cancelled) {
                    reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
                } else {
                    reject(new Error(navigator.onLine ? 'Network error during chunk upload.' : 'Network offline during chunk upload.'));
                }
            };

            xhr.ontimeout = () => {
                runner.activeXhrs.delete(xhr);
                reject(new Error('Chunk upload timed out.'));
            };

            xhr.onabort = () => {
                runner.activeXhrs.delete(xhr);
                if (runner.unloading || isPageUnloading) {
                    reject(Object.assign(new Error('Page navigating'), { isUnload: true }));
                } else if (runner.paused) {
                    reject(Object.assign(new Error('Upload paused'), { isPause: true }));
                } else {
                    reject(Object.assign(new Error('Upload cancelled by user.'), { isAbort: true }));
                }
            };

            xhr.send(blob);
        });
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
            if (runner && runner.waiters) {
                runner.waiters.add(finish);
            }
            if (!navigator.onLine) {
                window.addEventListener('online', finish, { once: true });
            }
            timerId = setTimeout(finish, waitMs);
        });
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
                    renderDock();
                    notifySubscribers(statusRecord.sessionId, 'progress', statusRecord);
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
                        renderDock();
                        notifySubscribers(statusRecord.sessionId, 'progress', statusRecord);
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
                renderDock();
            }
            await waitForOnlineOrDelay(Math.min(8000, 800 * Math.pow(2, attempt - 1)), runner);
        }
    }

    async function executeWithSessionLock(sessionId, workFn) {
        if (navigator.locks && typeof navigator.locks.request === 'function') {
            return navigator.locks.request('filesphere_upload_' + sessionId, { ifAvailable: true }, async (lock) => {
                if (!lock) {
                    return { lockedElsewhere: true };
                }
                return workFn();
            });
        }
        return workFn();
    }

    async function startMultipartUpload(file, { fileHandle = null, folderId = null, targetFileId = null } = {}) {
        const initEndpoint = targetFileId
            ? '/api/files/' + targetFileId + '/versions/multipart/init'
            : '/api/files/multipart/init';
        const initPayload = {
            filename: file.name,
            contentType: inferUploadContentType(file),
            size: file.size,
            fileLastModified: file.lastModified
        };
        if (!targetFileId && folderId) {
            initPayload.folderId = folderId;
        }

        const initRes = await authFetch(initEndpoint, {
            method: 'POST',
            body: JSON.stringify(initPayload)
        });
        const initData = await initRes.json().catch(() => ({}));
        if (!initRes.ok) {
            throw new Error(formatHttpError(initRes.status, initData, 'Could not initialize multipart upload'));
        }

        const record = {
            sessionId: initData.sessionId,
            uploadId: initData.uploadId,
            objectKey: initData.objectKey,
            uploadMode: initData.uploadMode,
            targetFileId: targetFileId || null,
            folderId: targetFileId ? null : (folderId || null),
            filename: file.name,
            contentType: inferUploadContentType(file),
            declaredSize: file.size,
            fileLastModified: file.lastModified,
            partSizeBytes: initData.partSizeBytes,
            totalParts: initData.totalParts,
            status: 'IN_PROGRESS',
            completedParts: {},
            uploadedBytes: 0,
            fileHandle: fileHandle || null,
            ownerUserId: getCurrentOwnerId(),
            needsFileSelection: false,
            permissionRequired: false,
            createdAt: new Date().toISOString(),
            lastActivityAt: new Date().toISOString(),
            expiresAt: initData.expiresAt,
            errorMessage: null
        };

        sessionMemoryFiles.set(record.sessionId, file);
        cachedSessions.set(record.sessionId, record);
        await idbPut(record);
        postBc({ type: 'updated', sessionId: record.sessionId });
        renderDock();
        notifySubscribers(record.sessionId, 'started', record);

        return runSessionUpload(record.sessionId, file);
    }

    async function runSessionUpload(sessionId, file) {
        if (!file || activeRunners.has(sessionId)) {
            return null;
        }

        const lockResult = await executeWithSessionLock(sessionId, async () => {
            if (isPageUnloading) return { unloaded: true };

            const existingLocal = (await idbGet(sessionId)) || cachedSessions.get(sessionId) || {};
            let record = { ...existingLocal, sessionId, status: 'IN_PROGRESS' };
            cachedSessions.set(sessionId, record);
            const runner = {
                paused: false,
                cancelled: false,
                unloading: false,
                activeXhrs: new Set(),
                waiters: new Set(),
                session: record
            };
            activeRunners.set(sessionId, runner);

            try {
                // 1. Reconcile authoritative state from backend + S3 ListParts before transferring parts.
                const resumeResp = await fetchJsonWithRetry(
                    '/api/files/multipart/' + encodeURIComponent(sessionId) + '/resume',
                    { method: 'POST' },
                    runner,
                    record,
                    'Waiting for connection to resume...',
                    'Could not resume upload session'
                );
                const resumeData = resumeResp.data || {};
                if (!resumeResp.ok) {
                    if (resumeResp.status === 404 || resumeResp.status === 410 || resumeResp.status === 400) {
                        await idbDelete(sessionId);
                        cachedSessions.delete(sessionId);
                        renderDock();
                    }
                    throw new Error(formatHttpError(resumeResp.status, resumeData, 'Could not resume upload session'));
                }

                if (resumeData.status === 'COMPLETED' && resumeData.completedFileId != null) {
                    const completedFile = await finalizeCompletedClientState(resumeData);
                    return { completed: true, file: completedFile };
                }
                if (resumeData.status === 'COMPLETING' || resumeData.status === 'FAILED_RETRYABLE') {
                    const updated = await applyServerStatusRecord(resumeData, existingLocal.fileHandle || null);
                    renderDock();
                    notifySubscribers(sessionId, 'progress', updated);
                    if (updated.status === 'FAILED_RETRYABLE') {
                        await triggerRecoveryFinalizeIfNeeded(updated);
                    }
                    activeRunners.delete(sessionId);
                    const completedFile = await monitorFinalizationStatus(sessionId);
                    return { completed: true, file: completedFile };
                }

                const existingIdb = (await idbGet(sessionId)) || cachedSessions.get(sessionId) || {};
                const completedMap = toPartMap(resumeData.completedParts || []);
                record = {
                    ...existingIdb,
                    sessionId: resumeData.sessionId,
                    uploadId: resumeData.uploadId,
                    objectKey: resumeData.objectKey,
                    uploadMode: resumeData.uploadMode,
                    targetFileId: resumeData.targetFileId,
                    folderId: resumeData.folderId,
                    filename: resumeData.filename,
                    contentType: resumeData.contentType,
                    declaredSize: resumeData.declaredSize,
                    fileLastModified: resumeData.fileLastModified != null ? resumeData.fileLastModified : existingIdb.fileLastModified,
                    partSizeBytes: resumeData.partSizeBytes,
                    totalParts: resumeData.totalParts,
                    status: 'IN_PROGRESS',
                    completedParts: completedMap,
                    uploadedBytes: sumCompletedMapBytes(completedMap),
                    ownerUserId: getCurrentOwnerId(),
                    needsFileSelection: false,
                    permissionRequired: false,
                    phaseLabel: null,
                    lastActivityAt: resumeData.lastActivityAt,
                    expiresAt: resumeData.expiresAt,
                    errorMessage: null
                };
                runner.session = record;
                await idbPut(record);
                cachedSessions.set(sessionId, record);

                const totalParts = record.totalParts;
                const partSizeBytes = record.partSizeBytes;
                const isServerChunked = record.uploadMode !== 'S3_PRESIGNED';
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
            let newlyUploadedSinceResume = 0;

            const presignedUrlCache = new Map();
            const presignedBatchPromises = new Map();

            const emitProgress = (phaseLabel = null) => {
                if (runner.unloading || isPageUnloading) return;
                const completedSum = sumCompletedMapBytes(completedMap);
                let inFlightSum = 0;
                inFlightLoaded.forEach((v) => { inFlightSum += v; });
                const totalUploaded = Math.min(record.declaredSize, completedSum + inFlightSum);
                newlyUploadedSinceResume = Math.max(0, totalUploaded - baselineBytes);
                const elapsedSec = Math.max(0.15, (Date.now() - runStartedAt) / 1000);
                const speedBps = newlyUploadedSinceResume / elapsedSec;
                const remainingBytes = Math.max(0, record.declaredSize - totalUploaded);
                const etaSeconds = speedBps > 0 ? remainingBytes / speedBps : -1;
                const completedCount = Object.keys(completedMap).length;

                record.uploadedBytes = totalUploaded;
                record.completedCount = completedCount;
                record.phaseLabel = phaseLabel;

                progressState.set(sessionId, {
                    speedBps,
                    etaSeconds,
                    inFlightBytes: inFlightSum
                });
                postBc({
                    type: 'progress',
                    sessionId,
                    uploadedBytes: totalUploaded,
                    status: record.status,
                    completedCount,
                    speedBps,
                    etaSeconds,
                    inFlightBytes: inFlightSum
                });
                renderDock();
                notifySubscribers(sessionId, 'progress', record);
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
                    const batchNumbers = forceRefresh
                        ? [partNumber]
                        : missingParts.slice(sliceStart, sliceStart + URL_BATCH_SIZE);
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
                        {
                            method: 'POST',
                            body: JSON.stringify({ eTag, sizeBytes })
                        }
                    );
                    if (res.ok) {
                        const updated = await res.json().catch(() => null);
                        if (updated && updated.expiresAt) {
                            record.expiresAt = updated.expiresAt;
                            record.lastActivityAt = updated.lastActivityAt;
                        }
                    }
                } catch (_) {
                    // Part is already safely stored in S3 and will also be reconciled via ListParts if needed.
                }
            }

            emitProgress();

                let cursor = 0;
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
                            if (runner.paused) throw Object.assign(new Error('Upload paused'), { isPause: true });
                            if (runner.cancelled) throw Object.assign(new Error('Upload cancelled by user.'), { isAbort: true });
                            if (runner.unloading || isPageUnloading) throw Object.assign(new Error('Page navigating'), { isUnload: true });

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
                                completedMap[partNumber] = {
                                    partNumber,
                                    eTag: uploaded.eTag,
                                    sizeBytes: chunk.size
                                };
                                record.completedParts = completedMap;
                                record.lastActivityAt = new Date().toISOString();
                                await idbPut(record);
                                await confirmPartOnBackend(partNumber, uploaded.eTag, chunk.size);
                                emitProgress();
                                break;
                            } catch (err) {
                                inFlightLoaded.delete(partNumber);
                                emitProgress();

                                if (err.isUnload || err.isPause || err.isAbort) {
                                    throw err;
                                }

                                // Renew expired presigned S3 URL transparently without abandoning the upload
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

                                const nonRetryableBackend = err.httpStatus && (err.httpStatus === 401 || err.httpStatus === 404 || err.httpStatus === 410);
                                if (nonRetryableBackend || attempt >= MAX_PART_ATTEMPTS) {
                                    throw err;
                                }
                                await waitForOnlineOrDelay(Math.min(10000, 800 * Math.pow(2, attempt - 1)), runner);
                            }
                        }
                    }
                }

                const workerCount = Math.max(1, Math.min(CONCURRENCY, missingParts.length));
                await Promise.all(Array.from({ length: workerCount }, () => worker()));

                if (runner.unloading || isPageUnloading) {
                    return { unloaded: true };
                }
                if (runner.paused) {
                    record.status = 'PAUSED';
                    record.phaseLabel = null;
                    await idbPut(record);
                    renderDock();
                    notifySubscribers(sessionId, 'paused', record);
                    return { paused: true };
                }
                if (runner.cancelled) {
                    return { cancelled: true };
                }

                const sortedParts = [];
                for (let p = 1; p <= totalParts; p++) {
                    if (!completedMap[p] || !completedMap[p].eTag) {
                        throw new Error('Part ' + p + ' has not completed yet. Click Resume to retry remaining parts.');
                    }
                    sortedParts.push({ partNumber: p, eTag: completedMap[p].eTag });
                }

                record.status = 'COMPLETING';
                record.finalizationPhase = 'COMPLETING_S3';
                record.completedParts = completedMap;
                record.uploadedBytes = record.declaredSize;
                await idbPut(record);
                cachedSessions.set(sessionId, record);
                emitProgress(getFinalizationPhaseLabel(record));

                const finalizeResp = await fetchJsonWithRetry(
                    '/api/files/multipart/' + encodeURIComponent(sessionId) + '/finalize',
                    {
                        method: 'POST',
                        body: JSON.stringify({ parts: sortedParts })
                    },
                    runner,
                    record,
                    'Waiting for connection to start finalization...',
                    'Could not initiate durable upload finalization'
                );
                const finalizeData = finalizeResp.data || {};
                if (!finalizeResp.ok) {
                    throw new Error(formatHttpError(finalizeResp.status, finalizeData, 'Could not initiate upload finalization'));
                }

                await applyServerStatusRecord(finalizeData, record.fileHandle || null);
                if (finalizeData.status === 'COMPLETED' && finalizeData.completedFileId != null) {
                    const fileObj = await finalizeCompletedClientState(finalizeData);
                    return { completed: true, file: fileObj };
                }

                // Release local worker runner while keeping finalization durable across navigation.
                activeRunners.delete(sessionId);
                const completedFile = await monitorFinalizationStatus(sessionId);
                return { completed: true, file: completedFile };
            } catch (err) {
                if (err.isUnload || isPageUnloading) {
                    return { unloaded: true };
                }
                if (err.isPause) {
                    record.status = 'PAUSED';
                    record.phaseLabel = null;
                    await idbPut(record);
                    renderDock();
                    notifySubscribers(sessionId, 'paused', record);
                    return { paused: true };
                }
                if (err.isAbort) {
                    return { cancelled: true };
                }
                // Transient interruption (e.g. prolonged offline): keep session PAUSED/recoverable! NEVER auto-abort S3!
                record.status = 'PAUSED';
                record.phaseLabel = null;
                record.errorMessage = err.message || 'Upload interrupted. Click Resume to continue from last uploaded part.';
                cachedSessions.set(sessionId, record);
                await idbPut(record);
                try {
                    await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId) + '/pause', { method: 'POST' });
                } catch (_) {}
                renderDock();
                notifySubscribers(sessionId, 'error', record);
                if (typeof showToast === 'function') {
                    showToast(record.errorMessage, 'error');
                }
                throw err;
            } finally {
                wakeRunnerWaiters(runner);
                activeRunners.delete(sessionId);
            }
        });

        return lockResult && lockResult.file ? lockResult.file : lockResult;
    }

    async function pauseUpload(sessionId) {
        const runner = activeRunners.get(sessionId);
        if (runner) {
            runner.paused = true;
            wakeRunnerWaiters(runner);
            runner.activeXhrs.forEach((xhr) => {
                try { xhr.abort(); } catch (_) {}
            });
        }
        try {
            const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId) + '/pause', { method: 'POST' });
            if (res.ok) {
                const updated = await res.json();
                const current = cachedSessions.get(sessionId) || (await idbGet(sessionId)) || {};
                const merged = {
                    ...current,
                    status: updated.status || 'PAUSED',
                    uploadedBytes: updated.uploadedBytes != null ? updated.uploadedBytes : current.uploadedBytes,
                    completedParts: toPartMap(updated.completedParts || current.completedParts || {}),
                    lastActivityAt: updated.lastActivityAt,
                    expiresAt: updated.expiresAt
                };
                cachedSessions.set(sessionId, merged);
                await idbPut(merged);
            }
        } catch (_) {}
        postBc({ type: 'updated', sessionId });
        renderDock();
        notifySubscribers(sessionId, 'paused', cachedSessions.get(sessionId));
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

    async function resumeUpload(sessionId, options = {}) {
        const allowPrompt = options.allowPrompt !== false;
        const explicitFile = options.file || null;
        const session = cachedSessions.get(sessionId) || (await idbGet(sessionId));
        if (!session) {
            throw new Error('Upload session not found.');
        }

        let file = explicitFile || sessionMemoryFiles.get(sessionId) || null;
        let fileHandle = session.fileHandle || null;

        if (file) {
            const mismatch = verifyMatchingFile(file, session);
            if (mismatch) {
                if (typeof showToast === 'function') showToast(mismatch, 'error');
                session.errorMessage = mismatch;
                renderDock();
                notifySubscribers(sessionId, 'error', session);
                throw new Error(mismatch);
            }
        } else if (fileHandle && typeof fileHandle.queryPermission === 'function') {
            try {
                let perm = await fileHandle.queryPermission({ mode: 'read' });
                if (perm !== 'granted' && allowPrompt && typeof fileHandle.requestPermission === 'function') {
                    perm = await fileHandle.requestPermission({ mode: 'read' });
                }
                if (perm === 'granted') {
                    const handleFile = await fileHandle.getFile();
                    const mismatch = verifyMatchingFile(handleFile, session);
                    if (mismatch) {
                        session.errorMessage = mismatch;
                        session.needsFileSelection = true;
                        await idbPut(session);
                        renderDock();
                        throw new Error(mismatch);
                    }
                    file = handleFile;
                    session.permissionRequired = false;
                } else {
                    session.permissionRequired = true;
                    session.errorMessage = allowPrompt
                        ? 'File permission denied. Please select the original file "' + session.filename + '" to resume.'
                        : null;
                    await idbPut(session);
                    renderDock();
                    if (allowPrompt && typeof showToast === 'function') {
                        showToast(session.errorMessage, 'info');
                    }
                    return null;
                }
            } catch (err) {
                if (err && err.message && err.message.includes('does not match')) throw err;
                session.needsFileSelection = true;
                session.permissionRequired = false;
                await idbPut(session);
                renderDock();
                if (!allowPrompt) return null;
            }
        }

        if (!file) {
            if (!allowPrompt) {
                session.needsFileSelection = true;
                cachedSessions.set(sessionId, session);
                await idbPut(session);
                renderDock();
                return null;
            }
            const picked = await promptForMatchingFile(session);
            if (!picked) return null;
            const mismatch = verifyMatchingFile(picked.file, session);
            if (mismatch) {
                session.errorMessage = mismatch;
                renderDock();
                notifySubscribers(sessionId, 'error', session);
                if (typeof showToast === 'function') showToast(mismatch, 'error');
                throw new Error(mismatch);
            }
            file = picked.file;
            fileHandle = picked.fileHandle || fileHandle;
        }

        sessionMemoryFiles.set(sessionId, file);
        session.fileHandle = fileHandle || null;
        session.needsFileSelection = false;
        session.permissionRequired = false;
        session.errorMessage = null;
        session.status = 'IN_PROGRESS';
        cachedSessions.set(sessionId, session);
        await idbPut(session);
        renderDock();

        return runSessionUpload(sessionId, file);
    }

    async function confirmAndCancelUpload(sessionId, skipConfirm = false) {
        const session = cachedSessions.get(sessionId) || (await idbGet(sessionId));
        const name = session ? session.filename : 'this upload';
        if (!skipConfirm && typeof fsOpenModal === 'function') {
            return new Promise((resolve) => {
                fsOpenModal({
                    title: 'Cancel Multipart Upload',
                    confirmText: 'Cancel Upload',
                    confirmClass: 'small btn-delete',
                    cancelText: 'Keep Uploading',
                    buildBody: (body) => {
                        body.appendChild(fsEl('p', {
                            text: 'Cancel "' + name + '"? Uploaded parts will be aborted in storage and your quota reservation will be released.'
                        }));
                    },
                    onConfirm: async () => {
                        await cancelUploadImmediate(sessionId);
                        resolve(true);
                        return true;
                    }
                });
            });
        }
        return cancelUploadImmediate(sessionId);
    }

    async function cancelUploadImmediate(sessionId) {
        const runner = activeRunners.get(sessionId);
        if (runner) {
            runner.cancelled = true;
            wakeRunnerWaiters(runner);
            runner.activeXhrs.forEach((xhr) => {
                try { xhr.abort(); } catch (_) {}
            });
            activeRunners.delete(sessionId);
        }
        try {
            await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId), { method: 'DELETE' });
        } catch (_) {}
        await idbDelete(sessionId);
        sessionMemoryFiles.delete(sessionId);
        cachedSessions.delete(sessionId);
        progressState.delete(sessionId);
        postBc({ type: 'removed', sessionId });
        renderDock();
        notifySubscribers(sessionId, 'cancelled', null);
        if (typeof showToast === 'function') {
            showToast('Upload cancelled and reserved quota released.', 'info');
        }
    }

    function getFinalizationPhaseLabel(session) {
        if (!session) return 'Finalizing upload...';
        if (session.status === 'FAILED_RETRYABLE') {
            return 'Recovering upload — retrying database finalization...';
        }
        switch (session.finalizationPhase) {
            case 'COMPLETING_S3':
                return 'Finalizing upload...';
            case 'VERIFYING_INTEGRITY':
                return 'Verifying integrity...';
            case 'SAVING_METADATA':
                return 'Saving to FileSphere...';
            case 'RECOVERING':
                return 'Recovering upload...';
            default:
                return 'Finalizing upload...';
        }
    }

    async function fetchPersistedFileDetails(completedFileId, fallbackStatus) {
        if (completedFileId != null) {
            try {
                const res = await authFetch('/api/files/' + encodeURIComponent(completedFileId));
                if (res.ok) {
                    const data = await res.json().catch(() => null);
                    if (data && data.id != null) {
                        return data;
                    }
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

    async function finalizeCompletedClientState(statusObj) {
        const sid = statusObj.sessionId;
        if (finalizedClientSessions.has(sid)) {
            return null;
        }
        finalizedClientSessions.add(sid);
        const completedFile = await fetchPersistedFileDetails(statusObj.completedFileId, statusObj);
        await idbDelete(sid);
        sessionMemoryFiles.delete(sid);
        cachedSessions.delete(sid);
        progressState.delete(sid);
        retryFinalizeAt.delete(sid);
        postBc({ type: 'completed', sessionId: sid, file: completedFile });
        renderDock();
        notifySubscribers(sid, 'completed', completedFile);
        if (typeof showToast === 'function' && completedFile && completedFile.originalName) {
            showToast('Upload complete: ' + completedFile.originalName, 'success');
        }
        return completedFile;
    }

    async function applyServerStatusRecord(srv, fallbackHandle = null) {
        const ownerId = getCurrentOwnerId();
        const existing = cachedSessions.get(srv.sessionId) || (await idbGet(srv.sessionId)) || {};
        const completedMap = toPartMap(srv.completedParts || []);
        const isFinalizingState = srv.status === 'COMPLETING' || srv.status === 'FAILED_RETRYABLE';
        const merged = {
            sessionId: srv.sessionId,
            uploadId: srv.uploadId,
            objectKey: srv.objectKey,
            uploadMode: srv.uploadMode,
            targetFileId: srv.targetFileId,
            folderId: srv.folderId,
            filename: srv.filename,
            contentType: srv.contentType,
            declaredSize: srv.declaredSize,
            fileLastModified: srv.fileLastModified != null ? srv.fileLastModified : existing.fileLastModified,
            partSizeBytes: srv.partSizeBytes,
            totalParts: srv.totalParts,
            status: srv.status,
            finalizationPhase: srv.finalizationPhase || existing.finalizationPhase || null,
            finalizationStartedAt: srv.finalizationStartedAt || existing.finalizationStartedAt || null,
            finalizationAttempts: srv.finalizationAttempts || existing.finalizationAttempts || 0,
            lastError: srv.lastError || null,
            completedFileId: srv.completedFileId || null,
            completedParts: Object.keys(completedMap).length > 0 ? completedMap : (existing.completedParts || {}),
            completedCount: Math.max(Object.keys(completedMap).length, existing.completedCount || 0),
            uploadedBytes: isFinalizingState
                ? srv.declaredSize
                : (srv.uploadedBytes != null ? srv.uploadedBytes : sumCompletedMapBytes(completedMap)),
            fileHandle: existing.fileHandle || fallbackHandle || null,
            ownerUserId: ownerId,
            needsFileSelection: false,
            permissionRequired: false,
            phaseLabel: isFinalizingState ? getFinalizationPhaseLabel(srv) : null,
            createdAt: srv.createdAt || existing.createdAt,
            lastActivityAt: srv.lastActivityAt || existing.lastActivityAt,
            expiresAt: srv.expiresAt || existing.expiresAt,
            errorMessage: srv.status === 'FAILED_RETRYABLE'
                ? null
                : (srv.lastError || existing.errorMessage || null)
        };

        const hasFileSource = Boolean(sessionMemoryFiles.get(merged.sessionId) || merged.fileHandle);
        if (!hasFileSource
                && merged.status !== 'COMPLETED'
                && merged.status !== 'COMPLETING'
                && merged.status !== 'FAILED_RETRYABLE') {
            merged.needsFileSelection = true;
        }
        cachedSessions.set(merged.sessionId, merged);
        await idbPut(merged);
        return merged;
    }

    async function reconcileMissingActiveRecord(oldRec) {
        const sid = oldRec.sessionId;
        try {
            const statusRes = await authFetch('/api/files/multipart/' + encodeURIComponent(sid));
            if (statusRes.status === 404 || statusRes.status === 410) {
                await idbDelete(sid);
                cachedSessions.delete(sid);
                progressState.delete(sid);
                return null;
            }
            if (!statusRes.ok) {
                cachedSessions.set(sid, oldRec);
                return oldRec;
            }
            const statusData = await statusRes.json();
            if (statusData.status === 'COMPLETED' && statusData.completedFileId != null) {
                await finalizeCompletedClientState(statusData);
                return null;
            }
            if (statusData.status === 'ABORTED' || statusData.status === 'EXPIRED' || statusData.status === 'FAILED') {
                if (statusData.status === 'FAILED' && statusData.lastError && typeof showToast === 'function') {
                    showToast('Upload finalization failed: ' + statusData.lastError, 'error');
                }
                await idbDelete(sid);
                cachedSessions.delete(sid);
                progressState.delete(sid);
                return null;
            }
            return await applyServerStatusRecord(statusData, oldRec.fileHandle || null);
        } catch (_) {
            cachedSessions.set(sid, oldRec);
            return oldRec;
        }
    }

    async function triggerRecoveryFinalizeIfNeeded(sessionRecord) {
        const sid = sessionRecord.sessionId;
        const now = Date.now();
        const nextAllowed = retryFinalizeAt.get(sid) || 0;
        if (now < nextAllowed || isPageUnloading) {
            return;
        }
        retryFinalizeAt.set(sid, now + 5000);
        try {
            const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sid) + '/finalize', {
                method: 'POST',
                body: JSON.stringify({})
            });
            if (res.ok) {
                const data = await res.json().catch(() => null);
                if (data && data.status === 'COMPLETED' && data.completedFileId != null) {
                    await finalizeCompletedClientState(data);
                } else if (data) {
                    await applyServerStatusRecord(data);
                    renderDock();
                    notifySubscribers(sid, 'progress', cachedSessions.get(sid));
                }
            }
        } catch (_) {}
    }

    async function monitorFinalizationStatus(sessionId) {
        if (activeMonitors.has(sessionId)) {
            return activeMonitors.get(sessionId);
        }
        const monitorPromise = (async () => {
            try {
                while (!isPageUnloading) {
                    const res = await authFetch('/api/files/multipart/' + encodeURIComponent(sessionId));
                    if (res.ok) {
                        const data = await res.json();
                        if (data.status === 'COMPLETED' && data.completedFileId != null) {
                            return await finalizeCompletedClientState(data);
                        }
                        if (data.status === 'ABORTED' || data.status === 'EXPIRED' || data.status === 'FAILED') {
                            await idbDelete(sessionId);
                            cachedSessions.delete(sessionId);
                            progressState.delete(sessionId);
                            renderDock();
                            throw new Error(data.lastError || ('Upload finalization ended with status ' + data.status));
                        }
                        const updated = await applyServerStatusRecord(data);
                        renderDock();
                        notifySubscribers(sessionId, 'progress', updated);
                        if (updated.status === 'FAILED_RETRYABLE') {
                            await triggerRecoveryFinalizeIfNeeded(updated);
                        }
                    } else if (res.status === 404 || res.status === 410) {
                        await idbDelete(sessionId);
                        cachedSessions.delete(sessionId);
                        progressState.delete(sessionId);
                        renderDock();
                        throw new Error('Upload session no longer exists.');
                    }
                    await waitForOnlineOrDelay(1500);
                }
                return { unloaded: true };
            } finally {
                activeMonitors.delete(sessionId);
            }
        })();
        activeMonitors.set(sessionId, monitorPromise);
        return monitorPromise;
    }

    async function refreshFromBackend({ autoResumeActive = false } = {}) {
        if (typeof isLoggedIn === 'function' && !isLoggedIn()) return [];

        let serverSessions = [];
        try {
            const res = await authFetch('/api/files/multipart/active');
            if (!res.ok) return Array.from(cachedSessions.values());
            serverSessions = await res.json();
        } catch (_) {
            return Array.from(cachedSessions.values());
        }

        const ownerId = getCurrentOwnerId();
        const idbRecords = await idbGetAll();
        const serverIds = new Set(serverSessions.map((s) => s.sessionId));

        // Do NOT blindly purge IDB records that disappeared from /active -- query backend session status first!
        for (const oldRec of idbRecords) {
            if (!serverIds.has(oldRec.sessionId) && (!oldRec.ownerUserId || oldRec.ownerUserId === ownerId)) {
                await reconcileMissingActiveRecord(oldRec);
            }
        }

        const sessionsToAutoResume = [];
        const retryRecoverySessions = [];
        for (const srv of serverSessions) {
            const merged = await applyServerStatusRecord(srv);

            if (merged.status === 'FAILED_RETRYABLE') {
                retryRecoverySessions.push(merged);
            } else if (autoResumeActive
                    && (merged.status === 'INITIATED' || merged.status === 'IN_PROGRESS')
                    && !activeRunners.has(merged.sessionId)) {
                sessionsToAutoResume.push(merged.sessionId);
            }
        }

        renderDock();
        notifySubscribers(null, 'synced');

        for (const rec of retryRecoverySessions) {
            triggerRecoveryFinalizeIfNeeded(rec).catch(() => {});
        }
        for (const sid of sessionsToAutoResume) {
            resumeUpload(sid, { allowPrompt: false }).catch(() => {});
        }
        return Array.from(cachedSessions.values());
    }

    function getStatusBadge(session) {
        if (session.status === 'COMPLETED') return { text: 'Completed', cls: 'success' };
        if (session.status === 'FAILED_RETRYABLE') return { text: 'Recovering upload', cls: 'amber' };
        if (session.status === 'COMPLETING') {
            if (session.finalizationPhase === 'VERIFYING_INTEGRITY') {
                return { text: 'Verifying integrity', cls: 'teal' };
            }
            if (session.finalizationPhase === 'SAVING_METADATA') {
                return { text: 'Saving to FileSphere', cls: 'teal' };
            }
            if (session.finalizationPhase === 'RECOVERING') {
                return { text: 'Recovering upload', cls: 'amber' };
            }
            return { text: 'Finalizing', cls: 'teal' };
        }
        if (session.permissionRequired) return { text: 'Permission Needed', cls: 'amber' };
        if (session.needsFileSelection && !sessionMemoryFiles.has(session.sessionId) && !activeRunners.has(session.sessionId)) {
            return { text: 'Resume Ready', cls: 'amber' };
        }
        if (session.status === 'PAUSED') return { text: 'Paused', cls: 'amber' };
        if (activeRunners.has(session.sessionId)) return { text: 'Uploading', cls: 'teal' };
        return { text: session.status === 'IN_PROGRESS' ? 'Uploading' : 'Queued', cls: 'teal' };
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
        const sessions = Array.from(cachedSessions.values());
        if (sessions.length === 0) {
            root.classList.add('hidden');
            fsClear(root);
            return;
        }

        root.classList.remove('hidden');
        fsClear(root);

        const header = fsEl('div', { className: 'fs-upload-dock-header' });
        header.appendChild(fsEl('span', { className: 'fs-upload-dock-title', text: 'Uploads (' + sessions.length + ')' }));
        root.appendChild(header);

        const list = fsEl('div', { className: 'fs-upload-dock-list' });
        sessions.forEach((s) => {
            const card = fsEl('div', { className: 'fs-upload-item', dataset: { sessionId: s.sessionId } });
            card.dataset.sessionId = s.sessionId;

            const top = fsEl('div', { className: 'fs-upload-item-top' });
            top.appendChild(fsEl('span', { className: 'fs-upload-item-name', text: s.filename, title: s.filename }));
            const badge = getStatusBadge(s);
            top.appendChild(fsEl('span', { className: 'badge ' + badge.cls, text: badge.text }));
            card.appendChild(top);

            const total = Math.max(1, Number(s.declaredSize) || 1);
            const uploaded = Math.min(total, Math.max(0, Number(s.uploadedBytes) || 0));
            const pct = s.status === 'COMPLETED' ? 100 : ((s.status === 'COMPLETING' || s.status === 'FAILED_RETRYABLE') ? 99 : Math.min(99, Math.round((uploaded / total) * 100)));
            const completedParts = s.completedParts ? Object.keys(s.completedParts).length : (s.completedCount || 0);

            const barOuter = fsEl('div', { className: 'bar-outer', style: { marginTop: '6px' } });
            const barInner = fsEl('div', { className: 'bar-inner' });
            barInner.style.width = pct + '%';
            barOuter.appendChild(barInner);
            card.appendChild(barOuter);

            const prog = progressState.get(s.sessionId) || {};
            const metaText = fmtBytes(uploaded) + ' / ' + fmtBytes(total) + ' (' + pct + '%) • Part ' + completedParts + '/' + s.totalParts;
            const speedBits = [];
            if (activeRunners.has(s.sessionId) || (prog.speedBps && prog.speedBps > 0 && s.status === 'IN_PROGRESS')) {
                speedBits.push(formatRate(prog.speedBps));
                const eta = formatEta(prog.etaSeconds);
                if (eta) speedBits.push(eta);
            } else if (s.permissionRequired) {
                speedBits.push('Grant file access or re-select file to resume');
            } else if (s.needsFileSelection) {
                speedBits.push('Select original file to resume missing parts');
            } else if (s.status === 'PAUSED') {
                speedBits.push('Paused — uploaded parts preserved');
            }

            card.appendChild(fsEl('div', { className: 'fs-upload-item-meta', text: metaText }));
            if (s.phaseLabel || speedBits.length > 0) {
                card.appendChild(fsEl('div', { className: 'fs-upload-item-sub', text: s.phaseLabel || speedBits.join(' • ') }));
            }
            if (s.errorMessage) {
                card.appendChild(fsEl('div', { className: 'fs-upload-item-err', text: s.errorMessage }));
            }

            const actions = fsEl('div', { className: 'fs-upload-item-actions' });
            const isFinalizingState = s.status === 'COMPLETING' || s.status === 'FAILED_RETRYABLE' || s.status === 'COMPLETED';
            const isLocallyRunning = activeRunners.has(s.sessionId);
            const isRemotelyActive = !isLocallyRunning && s.status === 'IN_PROGRESS' && !s.needsFileSelection && !s.permissionRequired;

            if (s.status === 'FAILED_RETRYABLE') {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-primary fs-dock-retry-finalize',
                    text: 'Retry Finalize',
                    onClick: () => {
                        retryFinalizeAt.delete(s.sessionId);
                        triggerRecoveryFinalizeIfNeeded(s).catch(() => {});
                    }
                }));
            } else if (isLocallyRunning && !isFinalizingState) {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-secondary fs-dock-pause',
                    text: 'Pause',
                    onClick: () => pauseUpload(s.sessionId)
                }));
            } else if (!isFinalizingState && !isRemotelyActive) {
                const resumeLabel = s.permissionRequired
                    ? 'Grant Access'
                    : (s.needsFileSelection ? 'Select File to Resume' : 'Resume');
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-primary fs-dock-resume',
                    text: resumeLabel,
                    onClick: () => resumeUpload(s.sessionId, { allowPrompt: true }).catch(() => {})
                }));
                if (s.permissionRequired) {
                    actions.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'small btn-secondary fs-dock-reselect',
                        text: 'Choose File',
                        onClick: async () => {
                            const picked = await promptForMatchingFile(s);
                            if (picked) {
                                await resumeUpload(s.sessionId, { file: picked.file, allowPrompt: true }).catch(() => {});
                            }
                        }
                    }));
                }
            }

            if (s.status !== 'COMPLETING' && s.status !== 'FAILED_RETRYABLE' && s.status !== 'COMPLETED') {
                actions.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-delete fs-dock-cancel',
                    text: 'Cancel',
                    onClick: () => confirmAndCancelUpload(s.sessionId, false)
                }));
            }

            card.appendChild(actions);
            list.appendChild(card);
        });
        root.appendChild(list);
    }

    function initDock() {
        if (initStarted) {
            renderDock();
            return;
        }
        initStarted = true;
        if (typeof isLoggedIn === 'function' && !isLoggedIn()) return;

        ensureDockElement();
        refreshFromBackend({ autoResumeActive: true });

        window.addEventListener('online', () => {
            if (typeof isLoggedIn === 'function' && isLoggedIn()) {
                refreshFromBackend({ autoResumeActive: true });
            }
        });

        if (!pollTimer) {
            pollTimer = setInterval(() => {
                if (typeof isLoggedIn === 'function' && !isLoggedIn()) return;
                const hasFinalizing = Array.from(cachedSessions.values()).some(
                    (s) => s.status === 'COMPLETING' || s.status === 'FAILED_RETRYABLE'
                );
                if (hasFinalizing || (cachedSessions.size > 0 && activeRunners.size === 0)) {
                    refreshFromBackend({ autoResumeActive: false });
                }
            }, 1800);
        }
    }

    window.FileSphereUploadManager = {
        initDock,
        refreshFromBackend,
        startMultipartUpload,
        pauseUpload,
        resumeUpload,
        cancelUpload: confirmAndCancelUpload,
        subscribe,
        getActiveSessions: () => Array.from(cachedSessions.values()),
        getSessionProgress: (sessionId) => progressState.get(sessionId) || null,
        isRunningLocally: (sessionId) => activeRunners.has(sessionId),
        verifyMatchingFile,
        formatRate,
        formatEta
    };
})(window);
