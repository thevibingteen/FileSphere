if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const ALLOWED_EXTENSIONS = ['pdf', 'doc', 'docx', 'txt', 'jpg', 'jpeg', 'png', 'zip'];

let currentFolderId = null;
let folderPath = [{ id: null, name: 'My Drive' }];
let selectedUploadFile = null;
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
const selectedFileNameEl = document.getElementById('selected-file-name');
const selectedFileSizeEl = document.getElementById('selected-file-size');
const clearFileBtn = document.getElementById('clear-file-btn');
const progressWrap = document.getElementById('upload-progress-wrap');
const progressBar = document.getElementById('upload-progress-bar');
const progressLabel = document.getElementById('upload-progress-label');
const progressPct = document.getElementById('upload-progress-pct');
const viewListBtn = document.getElementById('view-list-btn');
const viewGridBtn = document.getElementById('view-grid-btn');
const foldersHeading = document.getElementById('folders-heading');

function getExtension(filename) {
    if (!filename || !filename.includes('.')) return '';
    return filename.slice(filename.lastIndexOf('.') + 1).trim().toLowerCase();
}

function fileTypeBadgeMeta(filename, contentType) {
    const ext = getExtension(filename);
    if (ext === 'pdf') return { label: 'PDF', cls: 'ft-pdf' };
    if (ext === 'doc' || ext === 'docx') return { label: ext.toUpperCase(), cls: 'ft-doc' };
    if (['jpg', 'jpeg', 'png'].includes(ext)) return { label: ext.toUpperCase(), cls: 'ft-img' };
    if (ext === 'zip') return { label: 'ZIP', cls: 'ft-zip' };
    if (ext === 'txt') return { label: 'TXT', cls: 'ft-txt' };
    if (contentType && contentType.startsWith('image/')) return { label: 'IMG', cls: 'ft-img' };
    return { label: ext ? ext.slice(0, 4).toUpperCase() : 'FILE', cls: 'ft-other' };
}

function setUploadFeedback(text, tone) {
    uploadMessage.textContent = text || '';
    uploadMessage.className = 'upload-feedback' + (text ? ' visible ' + (tone || 'info') : '');
}

function validateFileBeforeUpload(file) {
    if (!file) {
        return 'Please choose or drop a file first.';
    }
    if (file.size === 0) {
        return 'Cannot upload "' + file.name + '": file is empty (0 B).';
    }
    const ext = getExtension(file.name);
    if (!ext) {
        return 'Cannot upload "' + file.name + '" (' + fsFormatSize(file.size) + '): file extension is missing. Supported types: ' + ALLOWED_EXTENSIONS.join(', ') + '.';
    }
    if (!ALLOWED_EXTENSIONS.includes(ext)) {
        return 'Unsupported file type ".' + ext + '" (' + fsFormatSize(file.size) + '). Supported types: ' + ALLOWED_EXTENSIONS.join(', ') + '.';
    }
    return null;
}

function updateSelectedFile(file) {
    selectedUploadFile = file || null;
    if (!selectedFileBar) return;

    if (!file) {
        selectedFileBar.classList.add('hidden');
        selectedFileNameEl.textContent = '';
        selectedFileSizeEl.textContent = '';
        if (progressWrap) progressWrap.classList.add('hidden');
        setUploadFeedback('', '');
        return;
    }

    selectedFileNameEl.textContent = file.name;
    selectedFileSizeEl.textContent = fsFormatSize(file.size);
    selectedFileBar.classList.remove('hidden');

    const validationError = validateFileBeforeUpload(file);
    if (validationError) {
        setUploadFeedback(validationError, 'error');
    } else {
        setUploadFeedback('Ready to upload "' + file.name + '" (' + fsFormatSize(file.size) + ').', 'info');
    }
}

function xhrUpload(url, formData, fileSize, onProgress) {
    return new Promise((resolve, reject) => {
        const xhr = new XMLHttpRequest();
        xhr.open('POST', url, true);
        xhr.setRequestHeader('Authorization', 'Bearer ' + getToken());

        xhr.upload.onprogress = (e) => {
            if (e.lengthComputable && onProgress) {
                const pct = Math.min(100, Math.round((e.loaded / e.total) * 100));
                onProgress(pct, e.loaded, e.total);
            }
        };

        xhr.onload = () => {
            let parsed = null;
            try {
                parsed = xhr.responseText ? JSON.parse(xhr.responseText) : null;
            } catch (_) {
                parsed = null;
            }

            if (xhr.status >= 200 && xhr.status < 300) {
                resolve(parsed || {});
                return;
            }

            const serverMsg = parsed && parsed.message ? parsed.message : null;
            if (xhr.status === 401) {
                reject(new Error(serverMsg || 'Your session has expired. Please sign in again.'));
            } else if (xhr.status === 413) {
                reject(new Error(serverMsg || 'Upload rejected (HTTP 413): file exceeds maximum server upload size or storage quota.'));
            } else if (xhr.status === 409) {
                reject(new Error(serverMsg || 'This file already exists in your workspace.'));
            } else if (xhr.status === 400 || xhr.status === 404) {
                reject(new Error(serverMsg || 'Upload validation failed (HTTP ' + xhr.status + ').'));
            } else {
                reject(new Error(serverMsg || 'Server rejected upload (HTTP ' + xhr.status + ').'));
            }
        };

        xhr.onerror = () => {
            if (!navigator.onLine) {
                reject(new Error('Network offline: check your internet connection and try again.'));
            } else if (fileSize > 25 * 1024 * 1024) {
                reject(new Error('Connection interrupted: the server rejected or reset the transfer. Files of ' + fsFormatSize(fileSize) + ' exceed typical backend upload size limits.'));
            } else {
                reject(new Error('Cannot reach the FileSphere backend server. Ensure the server is running and try again.'));
            }
        };

        xhr.ontimeout = () => {
            reject(new Error('Upload timed out while waiting for the server to respond.'));
        };

        xhr.send(formData);
    });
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

    const items = [
        { label: 'Move to folder', action: () => moveFile(f.id, f.originalName) },
        { label: 'Share', action: () => shareFile(f.id, f.originalName) },
        { label: 'Upload new version', action: () => newVersion(f.id) },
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

function buildActionButtons(f) {
    const wrap = fsEl('div', { className: 'row-actions' });

    const dlBtn = fsEl('button', {
        type: 'button',
        className: 'small btn-download',
        onClick: () => downloadFile(f.id, f.originalName)
    });
    dlBtn.appendChild(fsIcon('download', 13));
    dlBtn.appendChild(fsEl('span', { text: 'Download' }));
    wrap.appendChild(dlBtn);

    const moreBtn = fsEl('button', {
        type: 'button',
        className: 'small actions-trigger',
        text: 'Actions ?',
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
    const textWrap = fsEl('div');
    const titleRow = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } });
    titleRow.appendChild(fsEl('span', { className: 'file-title', text: f.originalName }));
    titleRow.appendChild(fsEl('span', { className: 'badge', text: 'v' + f.currentVersion, style: { marginRight: '0' } }));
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
    info.appendChild(fsEl('div', { className: 'file-title', text: f.originalName }));
    info.appendChild(fsEl('div', {
        className: 'file-meta-sub',
        text: fsFormatSize(f.size) + ' • v' + f.currentVersion + ' • ' + new Date(f.createdAt).toLocaleDateString()
    }));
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
                    : 'Drag and drop a supported file above, or upload directly into this location.',
                ctaLabel: hasActiveFilter ? 'Clear filters' : 'Upload a file',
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

function loadEverything() {
    renderBreadcrumb();
    loadFolders();
    loadFiles();
}

// File input & drag-and-drop wiring
fileInput.addEventListener('change', () => {
    const file = fileInput.files && fileInput.files[0];
    updateSelectedFile(file || null);
});

if (browseFilesBtn) {
    browseFilesBtn.addEventListener('click', (e) => {
        e.stopPropagation();
        fileInput.click();
    });
}

if (clearFileBtn) {
    clearFileBtn.addEventListener('click', () => {
        fileInput.value = '';
        updateSelectedFile(null);
    });
}

if (dropZone) {
    dropZone.addEventListener('click', (e) => {
        if (e.target.closest('button')) return;
        fileInput.click();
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
    dropZone.addEventListener('drop', (e) => {
        const files = e.dataTransfer && e.dataTransfer.files;
        if (files && files.length > 0) {
            updateSelectedFile(files[0]);
        }
    });
}

uploadBtn.addEventListener('click', async () => {
    const file = selectedUploadFile || (fileInput.files && fileInput.files[0]);
    const validationError = validateFileBeforeUpload(file);
    if (validationError) {
        setUploadFeedback(validationError, 'error');
        return;
    }

    const formData = new FormData();
    formData.append('file', file);
    if (currentFolderId) formData.append('folderId', currentFolderId);

    uploadBtn.disabled = true;
    const origBtnText = uploadBtn.textContent;
    uploadBtn.textContent = 'Uploading...';
    if (progressWrap) {
        progressWrap.classList.remove('hidden');
        progressBar.style.width = '0%';
        progressLabel.textContent = 'Uploading ' + file.name + '...';
        progressPct.textContent = '0%';
    }
    setUploadFeedback('Uploading "' + file.name + '" (' + fsFormatSize(file.size) + ')...', 'info');

    try {
        const data = await xhrUpload('/api/files/upload', formData, file.size, (pct, loaded, total) => {
            if (progressWrap) {
                progressBar.style.width = pct + '%';
                progressLabel.textContent = fsFormatSize(loaded) + ' / ' + fsFormatSize(total);
                progressPct.textContent = pct + '%';
            }
        });

        if (progressWrap) {
            progressBar.style.width = '100%';
            progressPct.textContent = '100%';
        }
        setUploadFeedback('Uploaded "' + data.originalName + '" (' + fsFormatSize(data.size) + ').', 'success');
        showToast('Uploaded ' + data.originalName, 'success');
        fileInput.value = '';
        selectedUploadFile = null;
        if (selectedFileBar) selectedFileBar.classList.add('hidden');
        loadFiles();
    } catch (err) {
        if (progressWrap) progressWrap.classList.add('hidden');
        setUploadFeedback(err.message, 'error');
        showToast(err.message, 'error');
    } finally {
        uploadBtn.disabled = false;
        uploadBtn.textContent = origBtnText;
    }
});

async function downloadFile(id, filename) {
    try {
        const response = await authFetch('/api/files/' + id + '/download');
        if (!response.ok) {
            showToast('Download failed.', 'error');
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
                if (!response.ok) { showToast(data.message || 'Delete failed', 'error'); return false; }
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
        if (!file) return;

        const err = validateFileBeforeUpload(file);
        if (err) {
            showToast(err, 'error');
            return;
        }

        const formData = new FormData();
        formData.append('file', file);
        showToast('Uploading new version...', 'info');
        try {
            const data = await xhrUpload('/api/files/' + id + '/versions', formData, file.size);
            showToast('Uploaded as version ' + data.currentVersion + '.', 'success');
            loadFiles();
        } catch (uploadErr) {
            showToast(uploadErr.message, 'error');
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
                    left.appendChild(fsEl('div', {
                        text: 'Version ' + v.versionNumber + (v.contentType ? ' (' + v.contentType + ')' : ''),
                        style: { color: 'var(--text-main)', fontWeight: '600', fontSize: '13.5px' }
                    }));
                    left.appendChild(fsEl('div', {
                        className: 'muted',
                        text: fsFormatSize(v.size) + ' • ' + new Date(v.createdAt).toLocaleString()
                    }));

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
                    item.append(left, restoreBtn);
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
    let permSelect;
    let daysInput;
    let userGroup;
    let linkGroup;

    fsOpenModal({
        title: 'Share "' + (fileName || 'File') + '"',
        confirmText: 'Share',
        buildBody: (body) => {
            const typeLabel = fsEl('label', { text: 'Share mode' });
            modeSelect = fsEl('select');
            modeSelect.append(
                new Option('Share with FileSphere user', 'USER'),
                new Option('Create temporary public link', 'LINK')
            );
            typeLabel.appendChild(modeSelect);
            body.appendChild(typeLabel);

            userGroup = fsEl('div', { style: { marginTop: '12px' } });
            const emailLabel = fsEl('label', { text: 'Recipient email' });
            emailInput = fsEl('input');
            emailInput.type = 'email';
            emailInput.placeholder = 'teammate@example.com';
            emailLabel.appendChild(emailInput);

            const permLabel = fsEl('label', { text: 'Permission', style: { display: 'block', marginTop: '12px' } });
            permSelect = fsEl('select');
            permSelect.append(
                new Option('Viewer (read & download)', 'VIEWER'),
                new Option('Editor (can upload new versions)', 'EDITOR')
            );
            permLabel.appendChild(permSelect);
            userGroup.append(emailLabel, permLabel);

            linkGroup = fsEl('div', { className: 'hidden', style: { marginTop: '12px' } });
            const daysLabel = fsEl('label', { text: 'Expires in days (1–30, default 7)' });
            daysInput = fsEl('input');
            daysInput.type = 'number';
            daysInput.min = '1';
            daysInput.max = '30';
            daysInput.value = '7';
            daysLabel.appendChild(daysInput);
            linkGroup.appendChild(daysLabel);

            modeSelect.addEventListener('change', () => {
                const isLink = modeSelect.value === 'LINK';
                userGroup.classList.toggle('hidden', isLink);
                linkGroup.classList.toggle('hidden', !isLink);
            });

            body.append(userGroup, linkGroup);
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
                                text: 'Anyone with this link can download the file until ' + new Date(data.expiresAt).toLocaleString() + '.'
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

                showToast('Shared with ' + data.sharedWithEmail + ' (' + data.permission + ').', 'success');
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
                if (!response.ok) { showToast(data.message || 'Delete failed', 'error'); return false; }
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
loadEverything();
