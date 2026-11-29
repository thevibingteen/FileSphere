if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

const trashContainer = document.getElementById('trash-container');

function formatSize(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
}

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

async function loadTrash() {
    clear(trashContainer);
    trashContainer.appendChild(document.createTextNode('Loading...'));

    try {
        const response = await authFetch('/api/files/trash');
        const files = await response.json();
        if (!response.ok) throw new Error(files.message || 'Could not load Trash');

        clear(trashContainer);

        if (files.length === 0) {
            trashContainer.appendChild(el('div', { className: 'empty-state', text: 'Trash is empty.' }));
            return;
        }

        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['Name', 'Size', 'Deleted', 'Actions'].forEach(h => headRow.appendChild(el('th', { text: h })));
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        files.forEach(f => {
            const tr = document.createElement('tr');
            tr.appendChild(el('td', { text: f.originalName }));
            tr.appendChild(el('td', { text: formatSize(f.size) }));
            tr.appendChild(el('td', { text: new Date(f.deletedAt).toLocaleString() }));

            const actionsTd = document.createElement('td');
            actionsTd.appendChild(el('button', { className: 'small btn-restore', text: 'Restore', onClick: () => restoreFile(f.id) }));
            actionsTd.appendChild(el('button', { className: 'small btn-perm-delete', text: 'Delete Forever', onClick: () => permanentDelete(f.id) }));
            tr.appendChild(actionsTd);

            tbody.appendChild(tr);
        });
        table.appendChild(tbody);
        trashContainer.appendChild(table);

    } catch (err) {
        clear(trashContainer);
        trashContainer.appendChild(el('div', { className: 'empty-state', text: 'Error: ' + err.message }));
    }
}

async function restoreFile(id) {
    const response = await authFetch('/api/files/' + id + '/restore', { method: 'POST' });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Restore failed', 'error'); return; }
    showToast('File restored.', 'success');
    loadTrash();
}

async function permanentDelete(id) {
    if (!confirm('Permanently delete this file? This CANNOT be undone.')) return;
    const response = await authFetch('/api/files/' + id + '/permanent', { method: 'DELETE' });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Delete failed', 'error'); return; }
    showToast('File permanently deleted.', 'success');
    loadTrash();
}

loadTrash();
