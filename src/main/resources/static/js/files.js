if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const DEFAULT_ALLOWED_EXTENSIONS = ['pdf', 'doc', 'docx', 'txt', 'jpg', 'jpeg', 'png', 'zip', 'mkv', 'mp4', 'mov', 'avi', 'webm'];

let uploadConfig = {
    storageProvider: 'local',
    uploadMode: 'SERVER_CHUNKED',
    maxProxyUploadBytes: 25 * 1024 * 1024,
    maxMultipartFileSizeBytes: 5 * 1024 * 1024 * 1024,
    partSizeBytes: 16 * 1024 * 1024,
    allowedExtensions: DEFAULT_ALLOWED_EXTENSIONS.slice(),
    storageQuotaBytes: 10 * 1024 * 1024 * 1024,
    storageUsedBytes: 0,
    reservedBytes: 0,
    remainingQuotaBytes: 10 * 1024 * 1024 * 1024,
    maxConcurrentSmallUploads: 2,
    maxConcurrentLargeUploads: 1,
    multipartPartConcurrency: 3
};
let uploadConfigPromise = null;

let currentFolderId = null;
let folderPath = [{ id: null, name: 'My Drive' }];
let stagedSelections = []; // Array of { id, file, fileHandle }
let viewMode = localStorage.getItem('filesphere_view_mode') || 'list';

const fileInput = document.getElementById('file-input');
const uploadBtn = document.getElementById('upload-btn');
const uploadMessage = document.getElementById('upload-message');
const filesContainer = document.getElementById('files-container');
const foldersContainer = document.getElementById('folders-container');
const breadcrumbEl = document.getElementById('breadcrumb');
const searchInput = document.getElementById('search-input');
const typeFilter = document.getElementById('type-filter');
const sortBy = document.getElementById('sort-by');
const sortDir = document.getElementById('sort-dir');

const dropZone = document.getElementById('drop-zone');
const browseFilesBtn = document.getElementById('browse-files-btn');
const selectedFileBar = document.getElementById('selected-file-bar');
const selectedCountBadge = document.getElementById('selected-count-badge');
const selectedFileNameEl = document.getElementById('selected-file-name');
const selectedFileSizeEl = document.getElementById('selected-file-size');
const selectedQuotaSummaryEl = document.getElementById('selected-quota-summary');
const selectedFilesListEl = document.getElementById('selected-files-list');
const addMoreFilesBtn = document.getElementById('add-more-files-btn');
const clearFileBtn = document.getElementById('clear-file-btn');
const startQueueBtn = document.getElementById('start-queue-btn');
const uploadFormatsLabel = document.getElementById('upload-formats-label');
const viewListBtn = document.getElementById('view-list-btn');
const viewGridBtn = document.getElementById('view-grid-btn');
const foldersHeading = document.getElementById('folders-heading');
const protectionBannerSlot = document.getElementById('protection-banner-slot');
let filesProtectionStatus = null;

function isOperationProtected(opCode) {
    if (!filesProtectionStatus || !filesProtectionStatus.active) return false;
    const ops = filesProtectionStatus.restrictedOperations;
    return !Array.isArray(ops) || ops.includes(opCode);
}

async function refreshFilesProtectionStatus() {
    if (typeof fsFetchProtectionStatus !== 'function') return null;
    filesProtectionStatus = await fsFetchProtectionStatus();
    if (typeof fsRenderProtectionBanner === 'function') {
        fsRenderProtectionBanner(protectionBannerSlot, filesProtectionStatus);
    }
    return filesProtectionStatus;
}

function getAllowedExtensions() {
    return (uploadConfig && Array.isArray(uploadConfig.allowedExtensions) && uploadConfig.allowedExtensions.length > 0)
        ? uploadConfig.allowedExtensions
        : DEFAULT_ALLOWED_EXTENSIONS;
}

async function loadUploadConfig() {
    try {
        if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.refreshUploadConfig === 'function') {
            uploadConfig = Object.assign({}, uploadConfig, await window.FileSphereUploadManager.refreshUploadConfig());
        } else {
            const response = await authFetch('/api/files/upload-config');
            if (response.ok) {
                const data = await response.json();
                uploadConfig = Object.assign({}, uploadConfig, data || {});
            }
        }
        const exts = getAllowedExtensions();
        if (fileInput) {
            fileInput.setAttribute('accept', exts.map(e => '.' + e).join(','));
        }
        if (uploadFormatsLabel) {
            const maxLabel = fsFormatSize(uploadConfig.maxMultipartFileSizeBytes || (5 * 1024 * 1024 * 1024));
            const smallConc = uploadConfig.maxConcurrentSmallUploads || 2;
            const largeConc = uploadConfig.maxConcurrentLargeUploads || 1;
            uploadFormatsLabel.textContent = 'Supported types: ' + exts.join(', ') +
                ' (up to ' + maxLabel + ' • queue runs ' + smallConc + ' small / ' + largeConc + ' large at a time)';
        }
        if (stagedSelections.length > 0) {
            renderSelectionPanel();
        }
    } catch (_) {
        // Fall back safely when offline or unauthenticated.
    }
    return uploadConfig;
}

function ensureUploadConfig(force = false) {
    if (!uploadConfigPromise || force) {
        uploadConfigPromise = loadUploadConfig();
    }
    return uploadConfigPromise;
}

function getExtension(filename) {
    if (!filename || !filename.includes('.')) return '';
    return filename.slice(filename.lastIndexOf('.') + 1).trim().toLowerCase();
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

function setUploadFeedback(text, tone) {
    uploadMessage.textContent = text || '';
    uploadMessage.className = 'upload-feedback' + (text ? ' visible ' + (tone || 'info') : '');
}

function shouldUseMultipart(file) {
    if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.shouldUseMultipart === 'function') {
        return window.FileSphereUploadManager.shouldUseMultipart(file, uploadConfig);
    }
    if (!file) return false;
    const maxProxy = uploadConfig.maxProxyUploadBytes || (25 * 1024 * 1024);
    const partSize = uploadConfig.partSizeBytes || (16 * 1024 * 1024);
    return file.size > maxProxy || (uploadConfig.uploadMode === 'S3_PRESIGNED' && file.size > partSize);
}

function evaluateStagedBatch() {
    if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.evaluateFilesBatch === 'function') {
        return window.FileSphereUploadManager.evaluateFilesBatch(stagedSelections, uploadConfig, 0);
    }
    return stagedSelections.map(s => ({
        file: s.file,
        fileHandle: s.fileHandle || null,
        uploadKind: shouldUseMultipart(s.file) ? 'MULTIPART' : 'STANDARD',
        valid: true,
        quotaExceeded: false,
        reason: null
    }));
}

function renderSelectionPanel() {
    if (!selectedFileBar) return;
    if (stagedSelections.length === 0) {
        selectedFileBar.classList.add('hidden');
        if (selectedFilesListEl) fsClear(selectedFilesListEl);
        if (selectedCountBadge) selectedCountBadge.textContent = '0 selected';
        if (selectedFileNameEl) selectedFileNameEl.textContent = '';
        if (selectedFileSizeEl) selectedFileSizeEl.textContent = '';
        if (selectedQuotaSummaryEl) selectedQuotaSummaryEl.textContent = '';
        if (uploadBtn) uploadBtn.textContent = 'Upload';
        if (startQueueBtn) {
            startQueueBtn.textContent = 'Start upload';
            startQueueBtn.disabled = false;
        }
        return;
    }

    selectedFileBar.classList.remove('hidden');
    const evaluated = evaluateStagedBatch();
    const totalSize = stagedSelections.reduce((sum, s) => sum + (s.file ? s.file.size : 0), 0);
    const validCount = evaluated.filter(e => e.valid).length;
    const invalidCount = evaluated.length - validCount;

    if (selectedCountBadge) {
        selectedCountBadge.textContent = stagedSelections.length + (stagedSelections.length === 1 ? ' file selected' : ' files selected');
    }
    if (selectedFileNameEl) {
        selectedFileNameEl.textContent = validCount + ' ready' + (invalidCount > 0 ? ', ' + invalidCount + ' blocked' : '');
    }
    if (selectedFileSizeEl) {
        selectedFileSizeEl.textContent = 'Total size: ' + fsFormatSize(totalSize);
    }
    if (selectedQuotaSummaryEl) {
        if (window.FileSphereUploadManager && uploadConfig.storageQuotaBytes > 0) {
            const avail = window.FileSphereUploadManager.getProjectedAvailableQuota(uploadConfig, null);
            selectedQuotaSummaryEl.textContent = 'Remaining quota: ' + fsFormatSize(avail) + ' / ' + fsFormatSize(uploadConfig.storageQuotaBytes);
        } else {
            selectedQuotaSummaryEl.textContent = '';
        }
    }

    if (startQueueBtn) {
        startQueueBtn.textContent = validCount > 0 ? ('Upload (' + validCount + ')') : 'Queue files';
        startQueueBtn.disabled = false;
    }
    if (uploadBtn) {
        uploadBtn.textContent = stagedSelections.length > 0 ? ('Upload (' + validCount + ')') : 'Upload';
    }

    if (selectedFilesListEl) {
        fsClear(selectedFilesListEl);
        stagedSelections.forEach((entry, index) => {
            const evalResult = evaluated[index];
            const f = entry.file;
            const card = fsEl('div', { className: 'selected-file-row' + (evalResult.valid ? '' : ' invalid') });
            const info = fsEl('div', { className: 'selected-file-row-main' });
            const badgeMeta = fileTypeBadgeMeta(f.name, f.type);
            info.appendChild(fsEl('span', { className: 'file-type-badge ' + badgeMeta.cls, text: badgeMeta.label }));

            const textCol = fsEl('div', { className: 'selected-file-row-text' });
            const titleLine = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } });
            titleLine.appendChild(fsEl('span', { className: 'selected-file-name', text: f.name }));
            titleLine.appendChild(fsEl('span', { className: 'selected-file-size', text: fsFormatSize(f.size) }));
            titleLine.appendChild(fsEl('span', {
                className: 'badge',
                text: evalResult.uploadKind === 'MULTIPART' ? 'Multipart' : 'Standard',
                style: { marginRight: '0' }
            }));
            titleLine.appendChild(fsEl('span', {
                className: 'badge ' + (evalResult.valid ? 'teal' : (evalResult.quotaExceeded ? 'amber' : 'danger')),
                text: evalResult.valid ? 'Ready' : (evalResult.quotaExceeded ? 'Quota Exceeded' : 'Invalid'),
                style: { marginRight: '0' }
            }));
            textCol.appendChild(titleLine);

            if (!evalResult.valid && evalResult.reason) {
                textCol.appendChild(fsEl('div', { className: 'selected-file-error', text: evalResult.reason }));
            }
            info.appendChild(textCol);

            const removeBtn = fsEl('button', {
                type: 'button',
                className: 'small btn-secondary selected-file-remove',
                text: 'Remove',
                onClick: () => removeSelectedFile(entry.id)
            });

            card.append(info, removeBtn);
            selectedFilesListEl.appendChild(card);
        });
    }

    if (invalidCount > 0 && validCount > 0) {
        setUploadFeedback(validCount + ' file(s) ready to upload; ' + invalidCount + ' failed validation/quota checks and will not block valid files.', 'info');
    } else if (invalidCount > 0 && validCount === 0) {
        setUploadFeedback(evaluated[0].reason || 'Selected files cannot be uploaded.', 'error');
    } else {
        setUploadFeedback('Ready to upload ' + stagedSelections.length + ' file(s) (' + fsFormatSize(totalSize) + ').', 'info');
    }
}

function removeSelectedFile(selectionId) {
    stagedSelections = stagedSelections.filter(s => s.id !== selectionId);
    renderSelectionPanel();
    if (stagedSelections.length === 0) {
        setUploadFeedback('', '');
    }
}

async function addFilesToSelection(fileEntries) {
    await ensureUploadConfig(true);
    let addedCount = 0;
    let duplicateCount = 0;

    for (const raw of fileEntries || []) {
        const file = raw && raw.file ? raw.file : raw;
        if (!file) continue;
        const alreadyStaged = stagedSelections.some(s =>
            s.file.name === file.name &&
            s.file.size === file.size &&
            s.file.lastModified === file.lastModified
        );
        if (alreadyStaged) {
            duplicateCount++;
            continue;
        }
        stagedSelections.push({
            id: 'sel-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8),
            file,
            fileHandle: raw && raw.fileHandle ? raw.fileHandle : null
        });
        addedCount++;
    }

    renderSelectionPanel();
    if (duplicateCount > 0 && addedCount === 0) {
        setUploadFeedback('Selected file(s) are already in your selection list.', 'info');
    } else if (duplicateCount > 0) {
        showToast(duplicateCount + ' duplicate file(s) skipped from selection.', 'info');
    }
}

function renderBreadcrumb() {
    fsClear(breadcrumbEl);
    folderPath.forEach((f, index) => {
        if (index > 0) {
            breadcrumbEl.appendChild(fsEl('span', { text: '›', style: { opacity: '0.55' } }));
        }
        if (index === folderPath.length - 1) {
            breadcrumbEl.appendChild(fsEl('strong', { text: f.name }));
        } else {
            breadcrumbEl.appendChild(fsEl('a', { text: f.name, onClick: () => goToBreadcrumb(index) }));
        }
    });
}

function goToBreadcrumb(index) {
    folderPath = folderPath.slice(0, index + 1);
    currentFolderId = folderPath[folderPath.length - 1].id;
    loadEverything();
}

function openFolder(id, name) {
    folderPath.push({ id, name });
    currentFolderId = id;
    loadEverything();
}

async function loadFolders() {
    const url = currentFolderId ? `/api/folders?parentId=${currentFolderId}` : '/api/folders';
    try {
        const response = await authFetch(url);
        const folders = await response.json();
        fsClear(foldersContainer);
        if (!response.ok) return;

        if (foldersHeading) {
            foldersHeading.classList.toggle('hidden', folders.length === 0);
        }

        folders.forEach(f => {
            const card = fsEl('div', { className: 'folder-card', onClick: () => openFolder(f.id, f.name) });

            const main = fsEl('div', { className: 'folder-card-main' });
            const iconBox = fsEl('span', { className: 'folder-icon-box' });
            iconBox.appendChild(fsIcon('files', 18));
            main.appendChild(iconBox);
            main.appendChild(fsEl('span', { className: 'folder-name', text: f.name, title: f.name }));
            card.appendChild(main);

            const actions = fsEl('div', { className: 'folder-actions' });
            const renameBtn = fsEl('button', {
                type: 'button',
                className: 'icon-btn',
                title: 'Rename folder',
                onClick: (e) => { e.stopPropagation(); renameFolder(f.id, f.name); }
            });
            renameBtn.appendChild(fsIcon('edit', 14));

            const deleteBtn = fsEl('button', {
                type: 'button',
                className: 'icon-btn danger',
                title: 'Delete folder',
                onClick: (e) => { e.stopPropagation(); deleteFolder(f.id, f.name); }
            });
            deleteBtn.appendChild(fsIcon('trash', 14));
            if (isOperationProtected('DELETE_FOLDER')) {
                deleteBtn.disabled = true;
                deleteBtn.title = 'Paused while Automatic Protective Mode is active. Review alerts in Security Center.';
            }

            actions.append(renameBtn, deleteBtn);
            card.appendChild(actions);
            foldersContainer.appendChild(card);
        });
    } catch (_) {
        fsClear(foldersContainer);
    }
}

let activeActionMenu = null;

function closeActionMenu() {
    if (activeActionMenu) {
        activeActionMenu.remove();
        activeActionMenu = null;
    }
}

document.addEventListener('click', (e) => {
    if (activeActionMenu && !activeActionMenu.contains(e.target) && !e.target.closest('.actions-trigger')) {
        closeActionMenu();
    }
});
document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') closeActionMenu();
});
window.addEventListener('scroll', closeActionMenu, true);

function openActionMenu(triggerBtn, f) {
    const alreadyOpenForSame = activeActionMenu && activeActionMenu.dataset.fileId === String(f.id);
    closeActionMenu();
    if (alreadyOpenForSame) return;

    const menu = fsEl('div', { className: 'action-menu' });
    menu.dataset.fileId = String(f.id);
    menu.setAttribute('role', 'menu');

    const newVersionBlocked = isOperationProtected('UPLOAD_NEW_VERSION');
    const items = [
        { label: 'Move to folder', action: () => moveFile(f.id, f.originalName) },
        { label: 'Share', action: () => shareFile(f.id, f.originalName) },
        { label: 'Verify SHA-256', action: () => verifyFileIntegrityNow(f.id) },
        {
            label: 'Upload new version',
            disabled: newVersionBlocked,
            title: newVersionBlocked ? 'Paused while Automatic Protective Mode is active.' : '',
            action: () => newVersion(f.id)
        },
        { label: 'Version history', action: () => showVersions(f.id, f.originalName) },
    ];
    items.forEach(item => {
        const btn = fsEl('button', {
            type: 'button',
            className: 'action-menu-item',
            text: item.label,
            onClick: () => { closeActionMenu(); item.action(); }
        });
        btn.setAttribute('role', 'menuitem');
        if (item.disabled) {
            btn.disabled = true;
            if (item.title) btn.title = item.title;
        }
        menu.appendChild(btn);
    });

    menu.appendChild(fsEl('div', { className: 'action-menu-sep' }));
    const trashItem = fsEl('button', {
        type: 'button',
        className: 'action-menu-item danger',
        text: 'Move to Trash',
        onClick: () => { closeActionMenu(); deleteFile(f.id, f.originalName); }
    });
    trashItem.setAttribute('role', 'menuitem');
    if (isOperationProtected('MOVE_TO_TRASH')) {
        trashItem.disabled = true;
        trashItem.title = 'Paused while Automatic Protective Mode is active. Review alerts in Security Center.';
    }
    menu.appendChild(trashItem);

    document.body.appendChild(menu);
    const rect = triggerBtn.getBoundingClientRect();
    const menuRect = menu.getBoundingClientRect();
    const left = Math.max(8, Math.min(window.innerWidth - menuRect.width - 8, rect.right - menuRect.width));
    const top = Math.min(window.innerHeight - menuRect.height - 8, rect.bottom + 6);
    menu.style.left = left + 'px';
    menu.style.top = top + 'px';
    activeActionMenu = menu;
}

function integrityBadgeClass(status) {
    switch (String(status || '').toUpperCase()) {
        case 'VERIFIED':
            return 'badge success';
        case 'CORRUPTED':
            return 'badge danger';
        case 'UNVERIFIED':
        default:
            return 'badge warning';
    }
}

function buildActionButtons(f) {
    const wrap = fsEl('div', { className: 'row-actions' });

    const dlBtn = fsEl('button', {
        type: 'button',
        className: 'small btn-download',
        onClick: () => downloadFile(f.id, f.originalName)
    });
    dlBtn.appendChild(fsIcon('download', 13));
    dlBtn.appendChild(fsEl('span', { text: 'Download' }));
    if (String(f.integrityStatus || '').toUpperCase() === 'CORRUPTED') {
        dlBtn.disabled = true;
        dlBtn.title = 'Download blocked: SHA-256 verification detected corrupted storage bytes.';
    }
    wrap.appendChild(dlBtn);

    const moreBtn = fsEl('button', {
        type: 'button',
        className: 'small actions-trigger',
        text: 'Actions \u25BE',
        onClick: (e) => {
            e.stopPropagation();
            openActionMenu(moreBtn, f);
        }
    });
    moreBtn.setAttribute('aria-haspopup', 'menu');
    wrap.appendChild(moreBtn);
    return wrap;
}

function buildFileRow(f) {
    const tr = document.createElement('tr');
    const meta = fileTypeBadgeMeta(f.originalName, f.contentType);

    const nameTd = document.createElement('td');
    const cell = fsEl('div', { className: 'file-name-cell' });
    cell.appendChild(fsEl('span', { className: 'file-type-badge ' + meta.cls, text: meta.label }));
    const textWrap = fsEl('div', { style: { minWidth: '0', flex: '1' } });
    const titleRow = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', minWidth: '0' } });
    titleRow.appendChild(fsEl('span', { className: 'file-title', text: f.originalName, title: f.originalName }));
    titleRow.appendChild(fsEl('span', { className: 'badge', text: 'v' + f.currentVersion, style: { marginRight: '0', flexShrink: '0' } }));
    const intStatus = f.integrityStatus || 'UNVERIFIED';
    titleRow.appendChild(fsEl('span', {
        className: integrityBadgeClass(intStatus),
        text: intStatus,
        title: f.integrityMessage || (f.checksum ? 'SHA-256: ' + f.checksum : '')
    }));
    textWrap.appendChild(titleRow);
    cell.appendChild(textWrap);
    nameTd.appendChild(cell);
    tr.appendChild(nameTd);

    tr.appendChild(fsEl('td', { className: 'muted', text: f.contentType || '-' }));
    tr.appendChild(fsEl('td', { text: fsFormatSize(f.size) }));
    tr.appendChild(fsEl('td', { className: 'muted', text: new Date(f.createdAt).toLocaleString() }));

    const actionsTd = document.createElement('td');
    actionsTd.appendChild(buildActionButtons(f));
    tr.appendChild(actionsTd);
    return tr;
}

function buildFileCard(f) {
    const meta = fileTypeBadgeMeta(f.originalName, f.contentType);
    const card = fsEl('div', { className: 'file-card' });

    const top = fsEl('div', { className: 'file-name-cell' });
    top.appendChild(fsEl('span', { className: 'file-type-badge ' + meta.cls, text: meta.label }));
    const info = fsEl('div', { style: { minWidth: '0', flex: '1' } });
    info.appendChild(fsEl('div', { className: 'file-title', text: f.originalName, title: f.originalName }));
    const intStatus = f.integrityStatus || 'UNVERIFIED';
    const subRow = fsEl('div', { style: { display: 'flex', gap: '6px', alignItems: 'center', flexWrap: 'wrap', marginTop: '3px' } });
    subRow.appendChild(fsEl('span', {
        className: 'file-meta-sub',
        text: fsFormatSize(f.size) + ' • v' + f.currentVersion + ' • ' + new Date(f.createdAt).toLocaleDateString()
    }));
    subRow.appendChild(fsEl('span', { className: integrityBadgeClass(intStatus), text: intStatus }));
    info.appendChild(subRow);
    top.appendChild(info);
    card.appendChild(top);

    card.appendChild(buildActionButtons(f));
    return card;
}

function renderViewToggleState() {
    if (viewListBtn) viewListBtn.classList.toggle('active', viewMode === 'list');
    if (viewGridBtn) viewGridBtn.classList.toggle('active', viewMode === 'grid');
}

async function loadFiles() {
    fsClear(filesContainer);
    filesContainer.appendChild(fsEl('div', { className: 'card', text: 'Loading files...' }));

    const params = new URLSearchParams();
    const searchValue = searchInput.value.trim();
    if (searchValue) {
        params.set('search', searchValue);
    } else if (currentFolderId) {
        params.set('folderId', currentFolderId);
    }
    if (typeFilter.value) params.set('type', typeFilter.value);
    params.set('sortBy', sortBy.value);
    params.set('sortDir', sortDir.value);

    try {
        const response = await authFetch('/api/files?' + params.toString());
        const files = await response.json();
        if (!response.ok) throw new Error(files.message || 'Could not load files');

        fsClear(filesContainer);

        if (files.length === 0) {
            const hasActiveFilter = Boolean(searchValue || typeFilter.value);
            filesContainer.appendChild(fsEmptyState({
                icon: 'emptyCloud',
                title: hasActiveFilter ? 'No matching files found' : 'No files in this folder yet',
                description: hasActiveFilter
                    ? 'Try adjusting your search query or clearing the active file type filter.'
                    : 'Drag and drop supported files above, or upload directly into this location.',
                ctaLabel: hasActiveFilter ? 'Clear filters' : 'Select files',
                onCta: hasActiveFilter
                    ? () => {
                        searchInput.value = '';
                        typeFilter.value = '';
                        loadFiles();
                    }
                    : () => fileInput.click()
            }));
            return;
        }

        if (viewMode === 'grid') {
            const grid = fsEl('div', { className: 'file-grid' });
            files.forEach(f => grid.appendChild(buildFileCard(f)));
            filesContainer.appendChild(grid);
        } else {
            const scroll = fsEl('div', { className: 'table-scroll' });
            const table = document.createElement('table');
            const thead = document.createElement('thead');
            const headRow = document.createElement('tr');
            ['Name', 'Type', 'Size', 'Uploaded', 'Actions'].forEach(h => headRow.appendChild(fsEl('th', { text: h })));
            thead.appendChild(headRow);
            table.appendChild(thead);

            const tbody = document.createElement('tbody');
            files.forEach(f => tbody.appendChild(buildFileRow(f)));
            table.appendChild(tbody);
            scroll.appendChild(table);
            filesContainer.appendChild(scroll);
        }

    } catch (err) {
        fsClear(filesContainer);
        filesContainer.appendChild(fsEmptyState({
            icon: 'warning',
            title: 'Could not load files',
            description: err.message
        }));
    }
}

async function loadEverything() {
    await refreshFilesProtectionStatus();
    renderBreadcrumb();
    loadFolders();
    loadFiles();
}

window.addEventListener('fs-protection-changed', () => loadEverything());
window.addEventListener('fs-protection-blocked', () => {
    refreshFilesProtectionStatus().then(() => {
        loadFolders();
        loadFiles();
    });
});

async function openFileWithPickerOrInput() {
    if (typeof window.showOpenFilePicker === 'function') {
        try {
            const handles = await window.showOpenFilePicker({ multiple: true });
            if (handles && handles.length > 0) {
                const picked = [];
                for (const handle of handles) {
                    const file = await handle.getFile();
                    picked.push({ file, fileHandle: handle });
                }
                await addFilesToSelection(picked);
                return;
            }
        } catch (err) {
            if (err && err.name === 'AbortError') return;
        }
    }
    fileInput.click();
}

// File input & drag-and-drop wiring (multi-file cumulative selection)
fileInput.addEventListener('change', async () => {
    const files = Array.from(fileInput.files || []);
    fileInput.value = '';
    if (files.length > 0) {
        await addFilesToSelection(files.map(f => ({ file: f, fileHandle: null })));
    }
});

if (browseFilesBtn) {
    browseFilesBtn.addEventListener('click', (e) => {
        e.stopPropagation();
        openFileWithPickerOrInput();
    });
}

if (addMoreFilesBtn) {
    addMoreFilesBtn.addEventListener('click', (e) => {
        e.stopPropagation();
        openFileWithPickerOrInput();
    });
}

if (clearFileBtn) {
    clearFileBtn.addEventListener('click', () => {
        fileInput.value = '';
        stagedSelections = [];
        renderSelectionPanel();
        setUploadFeedback('', '');
    });
}

if (dropZone) {
    dropZone.addEventListener('click', (e) => {
        if (e.target.closest('button')) return;
        openFileWithPickerOrInput();
    });
    ['dragenter', 'dragover'].forEach(evt => {
        dropZone.addEventListener(evt, (e) => {
            e.preventDefault();
            dropZone.classList.add('dragover');
        });
    });
    ['dragleave', 'drop'].forEach(evt => {
        dropZone.addEventListener(evt, (e) => {
            e.preventDefault();
            dropZone.classList.remove('dragover');
        });
    });
    dropZone.addEventListener('drop', async (e) => {
        const droppedEntries = [];
        const items = e.dataTransfer && e.dataTransfer.items ? Array.from(e.dataTransfer.items) : [];
        if (items.length > 0) {
            for (const item of items) {
                if (item.kind !== 'file') continue;
                if (typeof item.getAsFileSystemHandle === 'function') {
                    try {
                        const handle = await item.getAsFileSystemHandle();
                        if (handle && handle.kind === 'file') {
                            const f = await handle.getFile();
                            droppedEntries.push({ file: f, fileHandle: handle });
                            continue;
                        }
                    } catch (_) {}
                }
                if (typeof item.getAsFile === 'function') {
                    const f = item.getAsFile();
                    if (f) droppedEntries.push({ file: f, fileHandle: null });
                }
            }
        } else if (e.dataTransfer && e.dataTransfer.files) {
            Array.from(e.dataTransfer.files).forEach(f => droppedEntries.push({ file: f, fileHandle: null }));
        }
        if (droppedEntries.length > 0) {
            await addFilesToSelection(droppedEntries);
        }
    });
}

async function startSelectedUploads() {
    if (stagedSelections.length === 0) {
        const direct = Array.from(fileInput.files || []);
        if (direct.length > 0) {
            await addFilesToSelection(direct.map(f => ({ file: f, fileHandle: null })));
            fileInput.value = '';
        }
    }

    if (stagedSelections.length === 0) {
        setUploadFeedback('Please choose or drop one or more files first.', 'error');
        return;
    }

    const batch = stagedSelections.slice();
    stagedSelections = [];
    fileInput.value = '';
    renderSelectionPanel();

    if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.enqueueFiles === 'function') {
        const res = await window.FileSphereUploadManager.enqueueFiles(batch, { folderId: currentFolderId });
        if (res.skippedDuplicates.length > 0 && res.createdItems.length === 0) {
            setUploadFeedback('All selected files are already active in the upload queue.', 'info');
            return;
        }
        if (res.validCount > 0 && res.failedCount > 0) {
            setUploadFeedback('Started ' + res.validCount + ' file(s); ' + res.failedCount + ' failed validation or quota checks.', 'info');
        } else if (res.validCount > 0) {
            setUploadFeedback('Queued ' + res.validCount + ' file(s) for upload.', 'info');
        } else if (res.failedCount > 0) {
            setUploadFeedback('No valid files could start (' + res.failedCount + ' blocked by validation/quota).', 'error');
        }
    }
}

if (uploadBtn) {
    uploadBtn.addEventListener('click', () => startSelectedUploads());
}
if (startQueueBtn) {
    startQueueBtn.addEventListener('click', () => startSelectedUploads());
}

if (window.FileSphereUploadManager) {
    window.FileSphereUploadManager.subscribe((eventType, _id, data) => {
        if (eventType === 'completed') {
            loadFiles();
            loadUploadConfig();
            if (stagedSelections.length > 0) renderSelectionPanel();
        } else if (eventType === 'config' && data) {
            uploadConfig = Object.assign({}, uploadConfig, data);
        }
    });
}

async function downloadFile(id, filename) {
    try {
        const response = await authFetch('/api/files/' + id + '/download');
        if (!response.ok) {
            let errMsg = 'Download failed.';
            try {
                const err = await response.json();
                if (err && err.message) errMsg = err.message;
            } catch (_) {
                // Keep generic failure text when error body is non-JSON.
            }
            showToast(errMsg, 'error');
            if (response.status === 409) loadFiles();
            return;
        }
        const blob = await response.blob();
        const url = window.URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = filename;
        a.click();
        window.URL.revokeObjectURL(url);
    } catch (_) {
        showToast('Network error while downloading file.', 'error');
    }
}

async function downloadVersionFile(fileId, versionId, filename) {
    try {
        const response = await authFetch('/api/files/' + fileId + '/versions/' + versionId + '/download');
        if (!response.ok) {
            let errMsg = 'Version download failed.';
            try {
                const err = await response.json();
                if (err && err.message) errMsg = err.message;
            } catch (_) {
                // Ignore non-JSON error payloads.
            }
            showToast(errMsg, 'error');
            return;
        }
        const blob = await response.blob();
        const url = window.URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = filename;
        a.click();
        window.URL.revokeObjectURL(url);
    } catch (_) {
        showToast('Network error while downloading version.', 'error');
    }
}

async function verifyFileIntegrityNow(fileId, onVerified) {
    try {
        const response = await authFetch('/api/recovery/files/' + fileId + '/verify', { method: 'POST' });
        const report = await response.json();
        if (!response.ok) {
            showToast(report.message || 'Verification failed.', 'error');
            return;
        }
        showToast(report.message || (report.verified ? 'SHA-256 verified.' : 'Integrity failure detected.'), report.verified ? 'success' : 'error');
        loadFiles();
        if (window.FileSphereRecoveryCenter && typeof window.FileSphereRecoveryCenter.showVerificationReportModal === 'function') {
            window.FileSphereRecoveryCenter.showVerificationReportModal(report, () => {
                loadFiles();
                if (typeof onVerified === 'function') onVerified();
            });
        }
    } catch (_) {
        showToast('Network error while verifying file integrity.', 'error');
    }
}

function deleteFile(id, name) {
    fsOpenModal({
        title: 'Move to Trash',
        confirmText: 'Move to Trash',
        confirmClass: 'small btn-delete',
        buildBody: (body) => {
            body.appendChild(fsEl('p', {
                text: 'Move "' + (name || 'this file') + '" to Trash? You can still restore it anytime from Trash.'
            }));
        },
        onConfirm: async () => {
            try {
                const response = await authFetch('/api/files/' + id, { method: 'DELETE' });
                const data = await response.json();
                if (!response.ok) {
                    if (typeof fsIsProtectiveModeError === 'function' && fsIsProtectiveModeError(response.status, data)) {
                        fsShowProtectionBlockedFeedback(data);
                        loadEverything();
                    } else {
                        showToast(data.message || 'Delete failed', 'error');
                    }
                    return false;
                }
                showToast('Moved to Trash.', 'success');
                loadFiles();
                return true;
            } catch (_) {
                showToast('Network error while moving file to Trash.', 'error');
                return false;
            }
        }
    });
}

function newVersion(id) {
    const picker = document.createElement('input');
    picker.type = 'file';
    picker.onchange = async () => {
        const file = picker.files && picker.files[0];
        if (!file || !window.FileSphereUploadManager) return;
        const result = await window.FileSphereUploadManager.enqueueFiles([{ file }], { targetFileId: id });
        if (result.validCount > 0) {
            setUploadFeedback('Queued new version "' + file.name + '" for upload.', 'info');
        } else if (result.createdItems[0] && result.createdItems[0].errorMessage) {
            showToast(result.createdItems[0].errorMessage, 'error');
        }
    };
    picker.click();
}

async function showVersions(id, fileName) {
    try {
        const response = await authFetch('/api/files/' + id + '/versions');
        const versions = await response.json();
        if (!response.ok) { showToast(versions.message || 'Could not load versions', 'error'); return; }

        fsOpenModal({
            title: 'Version History — ' + (fileName || 'File'),
            hideConfirm: true,
            cancelText: 'Close',
            buildBody: (body, close) => {
                if (versions.length === 0) {
                    body.appendChild(fsEl('p', { text: 'No version records found.' }));
                    return;
                }
                versions.forEach(v => {
                    const item = fsEl('div', { className: 'version-item' });
                    const left = fsEl('div');
                    const titleRow = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } });
                    titleRow.appendChild(fsEl('span', {
                        text: 'Version ' + v.versionNumber + (v.contentType ? ' (' + v.contentType + ')' : ''),
                        style: { color: 'var(--text-main)', fontWeight: '600', fontSize: '13.5px' }
                    }));
                    const vStatus = v.integrityStatus || 'UNVERIFIED';
                    titleRow.appendChild(fsEl('span', { className: integrityBadgeClass(vStatus), text: vStatus }));
                    left.appendChild(titleRow);
                    const shaShort = v.checksum ? (v.checksum.slice(0, 12) + '…' + v.checksum.slice(-8)) : '-';
                    left.appendChild(fsEl('div', {
                        className: 'muted',
                        title: v.checksum ? 'SHA-256: ' + v.checksum : '',
                        text: fsFormatSize(v.size) + ' • SHA-256 ' + shaShort + ' • ' + new Date(v.createdAt).toLocaleString()
                    }));

                    const actionGroup = fsEl('div', { style: { display: 'flex', gap: '6px', flexWrap: 'wrap' } });
                    const verifyBtn = fsEl('button', {
                        type: 'button',
                        className: 'small',
                        text: 'Verify',
                        onClick: async () => {
                            verifyBtn.disabled = true;
                            try {
                                const res = await authFetch('/api/recovery/files/' + id + '/versions/' + v.id + '/verify', { method: 'POST' });
                                const report = await res.json();
                                if (!res.ok) { showToast(report.message || 'Verification failed', 'error'); return; }
                                showToast(report.verified ? 'Version v' + v.versionNumber + ' verified.' : 'Integrity failure detected on v' + v.versionNumber + '.', report.verified ? 'success' : 'error');
                                close();
                                loadFiles();
                                if (window.FileSphereRecoveryCenter) {
                                    window.FileSphereRecoveryCenter.showVerificationReportModal(report, () => showVersions(id, fileName));
                                }
                            } catch (_) {
                                showToast('Network error verifying version.', 'error');
                            } finally {
                                verifyBtn.disabled = false;
                            }
                        }
                    });
                    const verDlBtn = fsEl('button', {
                        type: 'button',
                        className: 'small btn-download',
                        text: 'Download',
                        onClick: () => downloadVersionFile(id, v.id, fileName)
                    });
                    if (vStatus === 'CORRUPTED') {
                        verDlBtn.disabled = true;
                        verDlBtn.title = 'Download refused: version failed SHA-256 verification.';
                    }

                    const restoreBtn = fsEl('button', {
                        type: 'button',
                        className: 'small btn-restore',
                        text: 'Restore',
                        onClick: async () => {
                            restoreBtn.disabled = true;
                            try {
                                const res = await authFetch('/api/files/' + id + '/versions/' + v.id + '/restore', { method: 'POST' });
                                const data = await res.json();
                                if (!res.ok) { showToast(data.message || 'Restore failed', 'error'); return; }
                                showToast('Restored as version ' + data.currentVersion + '.', 'success');
                                close();
                                loadFiles();
                            } catch (_) {
                                showToast('Network error while restoring version.', 'error');
                            } finally {
                                restoreBtn.disabled = false;
                            }
                        }
                    });
                    if (vStatus === 'CORRUPTED') {
                        restoreBtn.disabled = true;
                        restoreBtn.title = 'Restore blocked: version is CORRUPTED.';
                    }
                    actionGroup.append(verifyBtn, verDlBtn, restoreBtn);
                    item.append(left, actionGroup);
                    body.appendChild(item);
                });
            }
        });
    } catch (_) {
        showToast('Could not fetch version history.', 'error');
    }
}

function shareFile(id, fileName) {
    let modeSelect;
    let emailInput;
    let verifyBtn;
    let verifyStatusEl;
    let permSelect;
    let confirmPreviewEl;
    let daysInput;
    let userGroup;
    let linkGroup;
    let activeListWrap;
    let verifiedRecipient = null;

    function updateConfirmPreview() {
        if (!confirmPreviewEl) return;
        const email = emailInput ? emailInput.value.trim() : '';
        const perm = permSelect ? permSelect.value : 'VIEWER';
        if (modeSelect && modeSelect.value === 'LINK') {
            const days = Number(daysInput ? daysInput.value : 7);
            confirmPreviewEl.textContent = 'Create view-only temporary link for "' + (fileName || 'file') + '" expiring in ' + days + ' day(s).';
        } else if (email) {
            const who = verifiedRecipient && verifiedRecipient.email === email.toLowerCase()
                ? (verifiedRecipient.name + ' (' + verifiedRecipient.email + ')')
                : email;
            confirmPreviewEl.textContent = 'Confirm sharing "' + (fileName || 'file') + '" with ' + who + ' as ' + perm + '.';
        } else {
            confirmPreviewEl.textContent = 'Enter a FileSphere account email and permission level to share.';
        }
    }

    async function verifyRecipientAccount() {
        if (!emailInput || !verifyStatusEl) return false;
        const email = emailInput.value.trim().toLowerCase();
        verifiedRecipient = null;
        if (!email) {
            verifyStatusEl.className = 'share-verify-status error';
            verifyStatusEl.textContent = 'Enter a recipient email address first.';
            verifyStatusEl.classList.remove('hidden');
            return false;
        }
        verifyBtn.disabled = true;
        try {
            const res = await authFetch('/api/users/lookup?email=' + encodeURIComponent(email));
            const data = await res.json().catch(() => ({}));
            verifyStatusEl.classList.remove('hidden');
            if (!res.ok) {
                verifyStatusEl.className = 'share-verify-status error';
                verifyStatusEl.textContent = data.message || 'Invalid recipient email address.';
                return false;
            }
            if (!data.exists) {
                verifyStatusEl.className = 'share-verify-status error';
                verifyStatusEl.textContent = data.message || 'No FileSphere user found with that email.';
                return false;
            }
            if (data.selfShare) {
                verifyStatusEl.className = 'share-verify-status error';
                verifyStatusEl.textContent = data.message || 'You cannot share a file with yourself.';
                return false;
            }
            verifiedRecipient = data;
            verifyStatusEl.className = 'share-verify-status success';
            verifyStatusEl.textContent = 'Verified FileSphere user: ' + data.name + ' (' + data.email + ')';
            updateConfirmPreview();
            return true;
        } catch (_) {
            verifyStatusEl.className = 'share-verify-status error';
            verifyStatusEl.textContent = 'Network error while verifying recipient email.';
            verifyStatusEl.classList.remove('hidden');
            return false;
        } finally {
            verifyBtn.disabled = false;
        }
    }

    async function loadActiveSharesForModal() {
        if (!activeListWrap) return;
        fsClear(activeListWrap);
        activeListWrap.appendChild(fsEl('div', { className: 'muted', text: 'Loading active shares...', style: { fontSize: '12px' } }));
        try {
            const res = await authFetch('/api/files/' + id + '/shares');
            const list = await res.json().catch(() => []);
            fsClear(activeListWrap);
            activeListWrap.appendChild(fsEl('div', {
                text: 'Active shares & links (' + list.length + ')',
                style: { fontWeight: '600', fontSize: '12.5px', color: 'var(--text-main)' }
            }));
            if (!res.ok || list.length === 0) {
                activeListWrap.appendChild(fsEl('div', {
                    className: 'muted',
                    text: 'Not shared with any collaborators or links yet.',
                    style: { fontSize: '12px', marginTop: '6px' }
                }));
                return;
            }
            list.forEach(s => {
                const row = fsEl('div', { className: 'share-active-item' });
                const left = fsEl('div');
                const desc = s.shareType === 'LINK'
                    ? ('Public link (' + s.permission + ') • Expires ' + new Date(s.expiresAt).toLocaleDateString())
                    : (s.sharedWithEmail + ' • ' + s.permission);
                left.appendChild(fsEl('span', { text: desc }));

                const btns = fsEl('div', { style: { display: 'flex', gap: '6px' } });
                if (s.shareType === 'LINK' && s.shareToken) {
                    const linkUrl = window.location.origin + '/api/shared/links/' + s.shareToken;
                    btns.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'small btn-secondary',
                        text: 'Copy',
                        onClick: async () => {
                            if (navigator.clipboard) {
                                await navigator.clipboard.writeText(linkUrl);
                                showToast('Share link copied.', 'success');
                            }
                        }
                    }));
                }
                btns.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small btn-delete',
                    text: 'Revoke',
                    onClick: async () => {
                        const revRes = await authFetch('/api/shares/' + s.id, { method: 'DELETE' });
                        if (revRes.ok) {
                            showToast('Sharing revoked.', 'success');
                            loadActiveSharesForModal();
                        } else {
                            showToast('Could not revoke share.', 'error');
                        }
                    }
                }));
                row.append(left, btns);
                activeListWrap.appendChild(row);
            });
        } catch (_) {
            fsClear(activeListWrap);
        }
    }

    fsOpenModal({
        title: 'Share "' + (fileName || 'File') + '"',
        confirmText: 'Confirm Share',
        buildBody: (body) => {
            const typeLabel = fsEl('label', { text: 'Share mode' });
            modeSelect = fsEl('select');
            modeSelect.append(
                new Option('Share with FileSphere user', 'USER'),
                new Option('Create temporary public link (Viewer)', 'LINK')
            );
            typeLabel.appendChild(modeSelect);
            body.appendChild(typeLabel);

            userGroup = fsEl('div', { style: { marginTop: '12px' } });
            userGroup.appendChild(fsEl('label', { text: 'Recipient FileSphere email' }));
            const lookupRow = fsEl('div', { className: 'share-lookup-row' });
            emailInput = fsEl('input');
            emailInput.id = 'share-recipient-email';
            emailInput.type = 'email';
            emailInput.placeholder = 'teammate@example.com';
            verifyBtn = fsEl('button', {
                type: 'button',
                className: 'small btn-secondary',
                text: 'Verify',
                onClick: () => verifyRecipientAccount()
            });
            verifyBtn.id = 'share-verify-btn';
            lookupRow.append(emailInput, verifyBtn);
            userGroup.appendChild(lookupRow);

            verifyStatusEl = fsEl('div', { className: 'share-verify-status hidden' });
            verifyStatusEl.id = 'share-verify-status';
            userGroup.appendChild(verifyStatusEl);

            const permLabel = fsEl('label', { text: 'Permission', style: { display: 'block', marginTop: '12px' } });
            permSelect = fsEl('select');
            permSelect.id = 'share-permission-select';
            permSelect.append(
                new Option('Viewer (read & download only)', 'VIEWER'),
                new Option('Editor (can download & upload new versions)', 'EDITOR')
            );
            permLabel.appendChild(permSelect);
            userGroup.appendChild(permLabel);

            linkGroup = fsEl('div', { className: 'hidden', style: { marginTop: '12px' } });
            const daysLabel = fsEl('label', { text: 'Expires in days (1–30, default 7)' });
            daysInput = fsEl('input');
            daysInput.type = 'number';
            daysInput.min = '1';
            daysInput.max = '30';
            daysInput.value = '7';
            daysLabel.appendChild(daysInput);
            linkGroup.appendChild(daysLabel);

            confirmPreviewEl = fsEl('div', {
                className: 'share-verify-status info',
                style: { marginTop: '12px' }
            });
            confirmPreviewEl.id = 'share-confirm-preview';

            activeListWrap = fsEl('div', { className: 'share-active-list' });

            emailInput.addEventListener('input', () => {
                verifiedRecipient = null;
                verifyStatusEl.classList.add('hidden');
                updateConfirmPreview();
            });
            permSelect.addEventListener('change', updateConfirmPreview);
            daysInput.addEventListener('input', updateConfirmPreview);
            modeSelect.addEventListener('change', () => {
                const isLink = modeSelect.value === 'LINK';
                userGroup.classList.toggle('hidden', isLink);
                linkGroup.classList.toggle('hidden', !isLink);
                updateConfirmPreview();
            });

            body.append(userGroup, linkGroup, confirmPreviewEl, activeListWrap);
            updateConfirmPreview();
            loadActiveSharesForModal();
        },
        onConfirm: async (close) => {
            let payload;
            if (modeSelect.value === 'LINK') {
                const days = Number(daysInput.value || 7);
                if (!Number.isFinite(days) || days < 1 || days > 30) {
                    showToast('Link expiry must be between 1 and 30 days.', 'error');
                    return false;
                }
                payload = { shareType: 'LINK', expiryMinutes: Math.round(days * 24 * 60) };
            } else {
                const email = emailInput.value.trim();
                if (!email) {
                    showToast('Please enter a recipient email address.', 'error');
                    return false;
                }
                if (!verifiedRecipient || verifiedRecipient.email !== email.toLowerCase()) {
                    const ok = await verifyRecipientAccount();
                    if (!ok) return false;
                }
                payload = { shareType: 'USER', targetEmail: email, permission: permSelect.value };
            }

            try {
                const response = await authFetch('/api/files/' + id + '/share', {
                    method: 'POST',
                    body: JSON.stringify(payload)
                });
                const data = await response.json();
                if (!response.ok) {
                    showToast(data.message || 'Sharing failed', 'error');
                    return false;
                }

                if (data.shareType === 'LINK') {
                    const url = window.location.origin + '/api/shared/links/' + data.shareToken;
                    close();
                    fsOpenModal({
                        title: 'Shareable Link Created',
                        confirmText: 'Copy Link',
                        cancelText: 'Done',
                        buildBody: (b) => {
                            b.appendChild(fsEl('p', {
                                text: 'Anyone with this view-only link can download the file until ' + new Date(data.expiresAt).toLocaleString() + '.'
                            }));
                            const out = fsEl('input');
                            out.type = 'text';
                            out.readOnly = true;
                            out.value = url;
                            out.addEventListener('focus', () => out.select());
                            b.appendChild(out);
                        },
                        onConfirm: async () => {
                            if (navigator.clipboard) {
                                await navigator.clipboard.writeText(url);
                                showToast('Share link copied to clipboard.', 'success');
                            }
                            return true;
                        }
                    });
                    return false;
                }

                showToast('Shared "' + (fileName || 'file') + '" with ' + data.sharedWithEmail + ' (' + data.permission + ').', 'success');
                return true;
            } catch (_) {
                showToast('Network error while sharing file.', 'error');
                return false;
            }
        }
    });
}

async function moveFile(id, fileName) {
    let folders = [];
    try {
        const res = await authFetch('/api/folders/all');
        if (res.ok) folders = await res.json();
    } catch (_) {
        folders = [];
    }

    let selectEl;
    fsOpenModal({
        title: 'Move "' + (fileName || 'File') + '"',
        confirmText: 'Move File',
        buildBody: (body) => {
            body.appendChild(fsEl('label', { text: 'Destination folder' }));
            selectEl = fsEl('select');
            selectEl.appendChild(new Option('My Drive (Root)', ''));
            folders.forEach(folder => {
                if (folder.id !== currentFolderId) {
                    selectEl.appendChild(new Option(folder.name + ' (#' + folder.id + ')', String(folder.id)));
                }
            });
            body.appendChild(selectEl);
        },
        onConfirm: async () => {
            const folderId = selectEl.value === '' ? null : Number(selectEl.value);
            try {
                const response = await authFetch('/api/files/' + id + '/move', {
                    method: 'PUT',
                    body: JSON.stringify({ folderId })
                });
                const data = await response.json();
                if (!response.ok) { showToast(data.message || 'Move failed', 'error'); return false; }
                showToast('File moved.', 'success');
                loadFiles();
                return true;
            } catch (_) {
                showToast('Network error while moving file.', 'error');
                return false;
            }
        }
    });
}

document.getElementById('new-folder-btn').addEventListener('click', () => {
    let nameInput;
    fsOpenModal({
        title: 'Create New Folder',
        confirmText: 'Create Folder',
        buildBody: (body) => {
            body.appendChild(fsEl('label', { text: 'Folder name' }));
            nameInput = fsEl('input');
            nameInput.type = 'text';
            nameInput.placeholder = 'e.g. Project Reports';
            body.appendChild(nameInput);
            setTimeout(() => nameInput.focus(), 40);
        },
        onConfirm: async () => {
            const name = nameInput.value.trim();
            if (!name) {
                showToast('Folder name cannot be blank.', 'error');
                return false;
            }
            try {
                const response = await authFetch('/api/folders', {
                    method: 'POST',
                    body: JSON.stringify({ name, parentFolderId: currentFolderId })
                });
                const data = await response.json();
                if (!response.ok) { showToast(data.message || 'Could not create folder', 'error'); return false; }
                showToast('Folder created.', 'success');
                loadFolders();
                return true;
            } catch (_) {
                showToast('Network error while creating folder.', 'error');
                return false;
            }
        }
    });
});

function renameFolder(id, oldName) {
    let nameInput;
    fsOpenModal({
        title: 'Rename Folder',
        confirmText: 'Save Name',
        buildBody: (body) => {
            body.appendChild(fsEl('label', { text: 'New folder name' }));
            nameInput = fsEl('input');
            nameInput.type = 'text';
            nameInput.value = oldName;
            body.appendChild(nameInput);
            setTimeout(() => nameInput.focus(), 40);
        },
        onConfirm: async () => {
            const name = nameInput.value.trim();
            if (!name || name === oldName) return true;
            try {
                const response = await authFetch('/api/folders/' + id, {
                    method: 'PUT',
                    body: JSON.stringify({ name })
                });
                const data = await response.json();
                if (!response.ok) { showToast(data.message || 'Rename failed', 'error'); return false; }
                showToast('Folder renamed.', 'success');
                loadFolders();
                return true;
            } catch (_) {
                showToast('Network error while renaming folder.', 'error');
                return false;
            }
        }
    });
}

function deleteFolder(id, name) {
    fsOpenModal({
        title: 'Delete Folder',
        confirmText: 'Delete Folder',
        confirmClass: 'small btn-delete',
        buildBody: (body) => {
            body.appendChild(fsEl('p', {
                text: 'Delete folder "' + (name || '') + '"? Folders can only be deleted when empty.'
            }));
        },
        onConfirm: async () => {
            try {
                const response = await authFetch('/api/folders/' + id, { method: 'DELETE' });
                const data = await response.json();
                if (!response.ok) {
                    if (typeof fsIsProtectiveModeError === 'function' && fsIsProtectiveModeError(response.status, data)) {
                        fsShowProtectionBlockedFeedback(data);
                        loadEverything();
                    } else {
                        showToast(data.message || 'Delete failed', 'error');
                    }
                    return false;
                }
                showToast('Folder deleted.', 'success');
                loadFolders();
                return true;
            } catch (_) {
                showToast('Network error while deleting folder.', 'error');
                return false;
            }
        }
    });
}

if (viewListBtn) {
    viewListBtn.addEventListener('click', () => {
        viewMode = 'list';
        localStorage.setItem('filesphere_view_mode', 'list');
        renderViewToggleState();
        loadFiles();
    });
}

if (viewGridBtn) {
    viewGridBtn.addEventListener('click', () => {
        viewMode = 'grid';
        localStorage.setItem('filesphere_view_mode', 'grid');
        renderViewToggleState();
        loadFiles();
    });
}

searchInput.addEventListener('input', () => loadFiles());
typeFilter.addEventListener('change', () => loadFiles());
sortBy.addEventListener('change', () => loadFiles());
sortDir.addEventListener('change', () => loadFiles());

renderViewToggleState();
ensureUploadConfig();
loadEverything();
