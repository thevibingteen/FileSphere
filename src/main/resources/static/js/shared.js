if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const sharedContainer = document.getElementById('shared-container');

function el(tag, opts = {}) {
    const node = document.createElement(tag);
    if (opts.text !== undefined) node.textContent = opts.text;
    if (opts.className) node.className = opts.className;
    if (opts.onClick) node.addEventListener('click', opts.onClick);
    return node;
}

function clear(container) {
    while (container.firstChild) container.removeChild(container.firstChild);
}

async function loadShared() {
    clear(sharedContainer);
    sharedContainer.appendChild(document.createTextNode('Loading...'));

    try {
        const response = await authFetch('/api/shared');
        const shares = await response.json();
        if (!response.ok) throw new Error(shares.message || 'Could not load shared files');

        clear(sharedContainer);

        if (shares.length === 0) {
            sharedContainer.appendChild(el('div', { className: 'empty-state', text: 'No one has shared any files with you yet.' }));
            return;
        }

        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['File', 'Shared by', 'Permission', 'Expires', 'Actions'].forEach(h => headRow.appendChild(el('th', { text: h })));
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        shares.forEach(s => {
            const tr = document.createElement('tr');
            tr.appendChild(el('td', { text: s.fileName }));
            tr.appendChild(el('td', { text: s.sharedByName || '-' }));
            tr.appendChild(el('td', { text: s.permission }));
            tr.appendChild(el('td', { text: s.expiresAt ? new Date(s.expiresAt).toLocaleString() : 'Never' }));

            const actionsTd = document.createElement('td');
            actionsTd.appendChild(el('button', {
                className: 'small', text: 'Download',
                onClick: () => downloadShared(s.fileId, s.fileName)
            }));
            tr.appendChild(actionsTd);

            tbody.appendChild(tr);
        });
        table.appendChild(tbody);
        sharedContainer.appendChild(table);

    } catch (err) {
        clear(sharedContainer);
        sharedContainer.appendChild(el('div', { className: 'empty-state', text: 'Error: ' + err.message }));
    }
}

async function downloadShared(fileId, filename) {
    // Reuses the normal authenticated file-download endpoint -- it already
    // allows access if the file was actively shared with the caller.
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
}

loadShared();
