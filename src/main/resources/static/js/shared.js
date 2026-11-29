if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const sharedContainer = document.getElementById('shared-container');

async function loadShared() {
    fsClear(sharedContainer);
    sharedContainer.appendChild(fsEl('div', { className: 'card', text: 'Loading shared files...' }));

    try {
        const response = await authFetch('/api/shared');
        const shares = await response.json();
        if (!response.ok) throw new Error(shares.message || 'Could not load shared files');

        fsClear(sharedContainer);

        if (shares.length === 0) {
            sharedContainer.appendChild(fsEmptyState({
                icon: 'shared',
                title: 'Nothing shared with you yet',
                description: 'When collaborators share files directly with your account, they will appear here with their permission level.',
            }));
            return;
        }

        const scroll = fsEl('div', { className: 'table-scroll' });
        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['File', 'Shared by', 'Permission', 'Expires', 'Actions'].forEach(h =>
            headRow.appendChild(fsEl('th', { text: h }))
        );
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        shares.forEach(s => {
            const tr = document.createElement('tr');
            tr.appendChild(fsEl('td', { text: s.fileName, style: { fontWeight: '600' } }));
            tr.appendChild(fsEl('td', { text: s.sharedByName || '-' }));

            const permTd = document.createElement('td');
            const badgeClass = s.permission === 'EDITOR' ? 'badge teal' : 'badge';
            permTd.appendChild(fsEl('span', { className: badgeClass, text: s.permission }));
            tr.appendChild(permTd);

            tr.appendChild(fsEl('td', {
                className: 'muted',
                text: s.expiresAt ? new Date(s.expiresAt).toLocaleString() : 'Never'
            }));

            const actionsTd = document.createElement('td');
            const dlBtn = fsEl('button', {
                type: 'button',
                className: 'small btn-download',
                onClick: () => downloadShared(s.fileId, s.fileName)
            });
            dlBtn.appendChild(fsIcon('download', 14));
            dlBtn.appendChild(fsEl('span', { text: 'Download' }));
            actionsTd.appendChild(dlBtn);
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
            showToast('Download failed (the share may have expired or been revoked).', 'error');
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

loadShared();
