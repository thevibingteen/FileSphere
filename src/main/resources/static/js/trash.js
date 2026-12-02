if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const trashContainer = document.getElementById('trash-container');
const protectionBannerSlot = document.getElementById('protection-banner-slot');
let trashProtectionStatus = null;

function isPermanentDeleteBlocked() {
    if (!trashProtectionStatus || !trashProtectionStatus.active) return false;
    const ops = trashProtectionStatus.restrictedOperations;
    return !Array.isArray(ops) || ops.includes('PERMANENT_DELETE');
}

async function loadTrash() {
    fsClear(trashContainer);
    trashContainer.appendChild(fsEl('div', { className: 'card', text: 'Loading Trash...' }));

    try {
        const [response, protection] = await Promise.all([
            authFetch('/api/files/trash'),
            typeof fsFetchProtectionStatus === 'function' ? fsFetchProtectionStatus() : Promise.resolve(null)
        ]);
        trashProtectionStatus = protection;
        if (typeof fsRenderProtectionBanner === 'function') {
            fsRenderProtectionBanner(protectionBannerSlot, trashProtectionStatus);
        }

        const files = await response.json();
        if (!response.ok) throw new Error(files.message || 'Could not load Trash');

        fsClear(trashContainer);

        if (files.length === 0) {
            trashContainer.appendChild(fsEmptyState({
                icon: 'trash',
                title: 'Trash is empty',
                description: 'Deleted files remain recoverable here until you restore them or permanently delete them to reclaim storage quota.'
            }));
            return;
        }

        const scroll = fsEl('div', { className: 'table-scroll' });
        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['Name', 'Size', 'Deleted', 'Actions'].forEach(h => headRow.appendChild(fsEl('th', { text: h })));
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        files.forEach(f => {
            const tr = document.createElement('tr');
            tr.appendChild(fsEl('td', { style: { maxWidth: '380px' } }));
            tr.lastChild.appendChild(fsEl('span', { className: 'file-title', text: f.originalName, title: f.originalName }));
            tr.appendChild(fsEl('td', { text: fsFormatSize(f.size) }));
            tr.appendChild(fsEl('td', { className: 'muted', text: new Date(f.deletedAt).toLocaleString() }));

            const actionsTd = document.createElement('td');
            const actionsWrap = fsEl('div', { className: 'row-actions' });
            actionsWrap.appendChild(fsEl('button', {
                type: 'button',
                className: 'small btn-restore',
                text: 'Restore',
                onClick: () => restoreFile(f.id)
            }));
            const permBtn = fsEl('button', {
                type: 'button',
                className: 'small btn-perm-delete',
                text: 'Delete Forever',
                onClick: () => permanentDelete(f.id, f.originalName)
            });
            if (isPermanentDeleteBlocked()) {
                permBtn.disabled = true;
                permBtn.title = 'Paused while Automatic Protective Mode is active. Review alerts in Security Center.';
            }
            actionsWrap.appendChild(permBtn);
            actionsTd.appendChild(actionsWrap);
            tr.appendChild(actionsTd);

            tbody.appendChild(tr);
        });
        table.appendChild(tbody);
        scroll.appendChild(table);
        trashContainer.appendChild(scroll);

    } catch (err) {
        fsClear(trashContainer);
        trashContainer.appendChild(fsEmptyState({
            icon: 'warning',
            title: 'Could not load Trash',
            description: err.message
        }));
    }
}

async function restoreFile(id) {
    try {
        const response = await authFetch('/api/files/' + id + '/restore', { method: 'POST' });
        const data = await response.json();
        if (!response.ok) { showToast(data.message || 'Restore failed', 'error'); return; }
        showToast('File restored to your workspace.', 'success');
        loadTrash();
    } catch (_) {
        showToast('Network error while restoring file.', 'error');
    }
}

function permanentDelete(id, name) {
    fsOpenModal({
        title: 'Delete Forever',
        confirmText: 'Delete Forever',
        confirmClass: 'small btn-perm-delete',
        buildBody: (body) => {
            body.appendChild(fsEl('p', {
                text: 'Permanently delete "' + (name || 'this file') + '" and all historical versions? This cannot be undone and immediately frees retained quota.'
            }));
        },
        onConfirm: async () => {
            try {
                const response = await authFetch('/api/files/' + id + '/permanent', { method: 'DELETE' });
                const data = await response.json();
                if (!response.ok) {
                    if (typeof fsIsProtectiveModeError === 'function' && fsIsProtectiveModeError(response.status, data)) {
                        fsShowProtectionBlockedFeedback(data);
                        loadTrash();
                    } else {
                        showToast(data.message || 'Permanent delete failed', 'error');
                    }
                    return false;
                }
                showToast('File permanently deleted.', 'success');
                loadTrash();
                return true;
            } catch (_) {
                showToast('Network error while deleting file permanently.', 'error');
                return false;
            }
        }
    });
}

loadTrash();
