if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const sharedContainer = document.getElementById('shared-container');
const sharedSummaryEl = document.getElementById('shared-summary');
const refreshSharedBtn = document.getElementById('refresh-shared-btn');
const protectionBannerSlot = document.getElementById('protection-banner-slot');
let sharedProtectionStatus = null;

function isSharedNewVersionBlocked() {
    if (!sharedProtectionStatus || !sharedProtectionStatus.active) return false;
    const ops = sharedProtectionStatus.restrictedOperations;
    return !Array.isArray(ops) || ops.includes('UPLOAD_NEW_VERSION');
}

function getSharedExtension(filename) {
    if (!filename || !filename.includes('.')) return '';
    return filename.slice(filename.lastIndexOf('.') + 1).trim().toLowerCase();
}

function sharedFileTypeMeta(filename, contentType) {
    const ext = getSharedExtension(filename);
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

function renderSharedSummary(shares) {
    if (!sharedSummaryEl) return;
    fsClear(sharedSummaryEl);
    if (!shares || shares.length === 0) {
        sharedSummaryEl.classList.add('hidden');
        return;
    }
    const viewerCount = shares.filter(s => s.permission !== 'EDITOR').length;
    const editorCount = shares.filter(s => s.permission === 'EDITOR').length;
    sharedSummaryEl.classList.remove('hidden');

    [
        { label: 'Total shared files', value: String(shares.length), cls: 'teal' },
        { label: 'View only (read & download)', value: String(viewerCount), cls: '' },
        { label: 'Editor access (can upload new version)', value: String(editorCount), cls: 'amber' }
    ].forEach(item => {
        const pill = fsEl('div', { className: 'shared-summary-pill' });
        pill.appendChild(fsEl('span', { className: 'badge ' + item.cls, text: item.value, style: { marginRight: '0' } }));
        pill.appendChild(fsEl('span', { text: item.label }));
        sharedSummaryEl.appendChild(pill);
    });
}

async function loadShared() {
    fsClear(sharedContainer);
    sharedContainer.appendChild(fsEl('div', { className: 'card', text: 'Loading shared files...' }));

    try {
        const [response, protection] = await Promise.all([
            authFetch('/api/shared'),
            typeof fsFetchProtectionStatus === 'function' ? fsFetchProtectionStatus() : Promise.resolve(null)
        ]);
        sharedProtectionStatus = protection;
        if (typeof fsRenderProtectionBanner === 'function') {
            fsRenderProtectionBanner(protectionBannerSlot, sharedProtectionStatus);
        }

        const shares = await response.json();
        if (!response.ok) throw new Error(shares.message || 'Could not load shared files');

        fsClear(sharedContainer);
        renderSharedSummary(shares);

        if (shares.length === 0) {
            sharedContainer.appendChild(fsEmptyState({
                icon: 'shared',
                title: 'Nothing shared with you yet',
                description: 'When other FileSphere users share files directly with your account, they will appear here with the sender details, granted permission (Viewer or Editor), access status, and download action.',
            }));
            return;
        }

        const scroll = fsEl('div', { className: 'table-scroll' });
        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['File', 'Owner / Sender', 'Date Shared', 'Permission', 'Access Status', 'Actions'].forEach(h =>
            headRow.appendChild(fsEl('th', { text: h }))
        );
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        shares.forEach(s => {
            const tr = document.createElement('tr');
            const meta = sharedFileTypeMeta(s.fileName, s.contentType);

            const fileTd = document.createElement('td');
            const cell = fsEl('div', { className: 'file-name-cell' });
            cell.appendChild(fsEl('span', { className: 'file-type-badge ' + meta.cls, text: meta.label }));
            const fileMetaWrap = fsEl('div', { style: { minWidth: '0', flex: '1' } });
            const titleLine = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', minWidth: '0' } });
            titleLine.appendChild(fsEl('span', { className: 'file-title', text: s.fileName, title: s.fileName }));
            if (s.currentVersion) {
                titleLine.appendChild(fsEl('span', { className: 'badge', text: 'v' + s.currentVersion, style: { marginRight: '0', flexShrink: '0' } }));
            }
            fileMetaWrap.appendChild(titleLine);
            const subParts = [];
            if (s.fileSize != null) subParts.push(fsFormatSize(s.fileSize));
            if (s.contentType) subParts.push(s.contentType);
            if (subParts.length > 0) {
                fileMetaWrap.appendChild(fsEl('div', { className: 'file-meta-sub', text: subParts.join(' • ') }));
            }
            cell.appendChild(fileMetaWrap);
            fileTd.appendChild(cell);
            tr.appendChild(fileTd);

            const senderTd = document.createElement('td');
            senderTd.appendChild(fsEl('div', { text: s.sharedByName || '-', style: { fontWeight: '600', fontSize: '13.5px' } }));
            if (s.sharedByEmail) {
                senderTd.appendChild(fsEl('div', { className: 'muted', text: s.sharedByEmail, style: { fontSize: '12px' } }));
            }
            tr.appendChild(senderTd);

            tr.appendChild(fsEl('td', {
                className: 'muted',
                text: s.createdAt ? new Date(s.createdAt).toLocaleString() : '-'
            }));

            const permTd = document.createElement('td');
            const isEditor = s.permission === 'EDITOR';
            permTd.appendChild(fsEl('span', {
                className: isEditor ? 'badge amber' : 'badge teal',
                text: isEditor ? 'EDITOR' : 'VIEWER',
                style: { marginRight: '0' }
            }));
            permTd.appendChild(fsEl('div', {
                className: 'muted',
                text: isEditor ? 'Can download & upload new version' : 'Read & download only',
                style: { fontSize: '11.5px', marginTop: '4px' }
            }));
            tr.appendChild(permTd);

            const statusTd = document.createElement('td');
            const statusText = s.status || 'ACTIVE';
            const statusClass = statusText === 'ACTIVE' ? 'success' : 'danger';
            statusTd.appendChild(fsEl('span', {
                className: 'badge ' + statusClass,
                text: statusText === 'ACTIVE' ? 'Active' : statusText,
                style: { marginRight: '0' }
            }));
            statusTd.appendChild(fsEl('div', {
                className: 'muted',
                text: s.expiresAt ? ('Expires ' + new Date(s.expiresAt).toLocaleString()) : 'No expiry',
                style: { fontSize: '11.5px', marginTop: '4px' }
            }));
            tr.appendChild(statusTd);

            const actionsTd = document.createElement('td');
            const actionsWrap = fsEl('div', { className: 'row-actions' });

            const dlBtn = fsEl('button', {
                type: 'button',
                className: 'small btn-download',
                onClick: () => downloadShared(s.fileId, s.fileName)
            });
            dlBtn.appendChild(fsIcon('download', 14));
            dlBtn.appendChild(fsEl('span', { text: 'Download' }));
            actionsWrap.appendChild(dlBtn);

            if (isEditor) {
                const verBtn = fsEl('button', {
                    type: 'button',
                    className: 'small btn-secondary btn-upload-version',
                    onClick: () => uploadNewSharedVersion(s.fileId, s.fileName)
                });
                verBtn.appendChild(fsIcon('upload', 14));
                verBtn.appendChild(fsEl('span', { text: 'New version' }));
                if (isSharedNewVersionBlocked()) {
                    verBtn.disabled = true;
                    verBtn.title = 'Paused while Automatic Protective Mode is active. Review alerts in Security Center.';
                }
                actionsWrap.appendChild(verBtn);
            }

            actionsTd.appendChild(actionsWrap);
            tr.appendChild(actionsTd);

            tbody.appendChild(tr);
        });
        table.appendChild(tbody);
        scroll.appendChild(table);
        sharedContainer.appendChild(scroll);

    } catch (err) {
        fsClear(sharedContainer);
        sharedContainer.appendChild(fsEmptyState({
            icon: 'warning',
            title: 'Could not load shared files',
            description: err.message
        }));
    }
}

async function downloadShared(fileId, filename) {
    try {
        const response = await authFetch('/api/files/' + fileId + '/download');
        if (!response.ok) {
            const errData = await response.json().catch(() => ({}));
            if (response.status === 409 && errData && errData.message) {
                showToast('Integrity verification blocked download: ' + errData.message, 'error');
            } else {
                showToast((errData && errData.message) || 'Download failed (the share may have expired or been revoked).', 'error');
            }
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
        showToast('Network error while downloading shared file.', 'error');
    }
}

function uploadNewSharedVersion(fileId, fileName) {
    const picker = document.createElement('input');
    picker.type = 'file';
    picker.onchange = async () => {
        const file = picker.files && picker.files[0];
        if (!file) return;

        if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.enqueueFiles === 'function') {
            const result = await window.FileSphereUploadManager.enqueueFiles([{ file }], { targetFileId: fileId });
            if (result.validCount > 0) {
                showToast('Uploading new version for "' + fileName + '"...', 'info');
            }
            return;
        }

        const formData = new FormData();
        formData.append('file', file);
        try {
            const res = await authFetch('/api/files/' + fileId + '/versions', {
                method: 'POST',
                body: formData
            });
            const data = await res.json().catch(() => ({}));
            if (!res.ok) {
                if (typeof fsIsProtectiveModeError === 'function' && fsIsProtectiveModeError(res.status, data)) {
                    fsShowProtectionBlockedFeedback(data);
                    loadShared();
                } else {
                    showToast(data.message || 'Could not upload new version.', 'error');
                }
                return;
            }
            showToast('Uploaded version ' + data.currentVersion + ' of "' + fileName + '".', 'success');
            loadShared();
        } catch (_) {
            showToast('Network error while uploading new version.', 'error');
        }
    };
    picker.click();
}

if (refreshSharedBtn) {
    refreshSharedBtn.addEventListener('click', () => loadShared());
}

if (window.FileSphereUploadManager) {
    window.FileSphereUploadManager.subscribe((eventType) => {
        if (eventType === 'completed') {
            loadShared();
        }
    });
}

loadShared();
