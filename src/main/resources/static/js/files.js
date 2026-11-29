if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

// currentFolderId=null means we're viewing the root of "My Drive".
// folderPath is a simple in-memory stack of {id, name} so we can render
// a breadcrumb and support "go back" without extra API calls.
let currentFolderId = null;
let folderPath = [{ id: null, name: 'My Drive' }];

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

function formatSize(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
}

// Small helper: build an element, set its text safely, wire an optional
// click handler. We NEVER build markup by concatenating strings that
// include a filename/folder name -- every value the user or another user
// supplied goes through .textContent, which the browser never parses as
// HTML/script, no matter what characters it contains.
function el(tag, opts = {}) {
    const node = document.createElement(tag);
    if (opts.text !== undefined) node.textContent = opts.text;
    if (opts.className) node.className = opts.className;
    if (opts.style) Object.assign(node.style, opts.style);
    if (opts.onClick) node.addEventListener('click', opts.onClick);
    return node;
}

function clear(container) {
    while (container.firstChild) container.removeChild(container.firstChild);
}

function renderBreadcrumb() {
    clear(breadcrumbEl);
    folderPath.forEach((f, index) => {
        if (index > 0) breadcrumbEl.appendChild(document.createTextNode(' / '));
        if (index === folderPath.length - 1) {
            breadcrumbEl.appendChild(document.createTextNode(f.name));
        } else {
            breadcrumbEl.appendChild(el('a', { text: f.name, onClick: () => goToBreadcrumb(index) }));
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
    const response = await authFetch(url);
    const folders = await response.json();

    clear(foldersContainer);
    if (!response.ok) return;

    folders.forEach(f => {
        const card = el('div', { className: 'folder-card', onClick: () => openFolder(f.id, f.name) });
        card.appendChild(document.createTextNode('📁 '));
        card.appendChild(document.createTextNode(f.name));

        const renameBtn = el('button', {
            className: 'small', text: '✎', style: { background: '#eee' },
            onClick: (e) => { e.stopPropagation(); renameFolder(f.id, f.name); }
        });
        const deleteBtn = el('button', {
            className: 'small btn-delete', text: '🗑',
            onClick: (e) => { e.stopPropagation(); deleteFolder(f.id); }
        });
        card.appendChild(renameBtn);
        card.appendChild(deleteBtn);
        foldersContainer.appendChild(card);
    });
}

function buildFileRow(f) {
    const tr = document.createElement('tr');

    const nameTd = document.createElement('td');
    nameTd.appendChild(document.createTextNode(f.originalName + ' '));
    nameTd.appendChild(el('span', { text: 'v' + f.currentVersion, style: { color: '#888', fontSize: '12px' } }));
    tr.appendChild(nameTd);

    tr.appendChild(el('td', { text: f.contentType || '-' }));
    tr.appendChild(el('td', { text: formatSize(f.size) }));
    tr.appendChild(el('td', { text: new Date(f.createdAt).toLocaleString() }));

    const actionsTd = document.createElement('td');
    actionsTd.appendChild(el('button', { className: 'small btn-download', text: 'Download', onClick: () => downloadFile(f.id, f.originalName) }));
    actionsTd.appendChild(el('button', { className: 'small btn-move', text: 'Move', onClick: () => moveFile(f.id) }));
    actionsTd.appendChild(el('button', { className: 'small', text: 'Share', style: { background: '#2d7a46', color: 'white' }, onClick: () => shareFile(f.id) }));
    actionsTd.appendChild(el('button', { className: 'small', text: 'New version', style: { background: '#6b4fa0', color: 'white' }, onClick: () => newVersion(f.id) }));
    actionsTd.appendChild(el('button', { className: 'small', text: 'Versions', style: { background: '#6b4fa0', color: 'white' }, onClick: () => showVersions(f.id) }));
    actionsTd.appendChild(el('button', { className: 'small btn-delete', text: 'Trash', onClick: () => deleteFile(f.id) }));
    tr.appendChild(actionsTd);

    return tr;
}

async function loadFiles() {
    clear(filesContainer);
    filesContainer.appendChild(document.createTextNode('Loading...'));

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

        clear(filesContainer);

        if (files.length === 0) {
            filesContainer.appendChild(el('div', { className: 'empty-state', text: 'No files here yet.' }));
            return;
        }

        const table = document.createElement('table');
        const thead = document.createElement('thead');
        const headRow = document.createElement('tr');
        ['Name', 'Type', 'Size', 'Uploaded', 'Actions'].forEach(h => headRow.appendChild(el('th', { text: h })));
        thead.appendChild(headRow);
        table.appendChild(thead);

        const tbody = document.createElement('tbody');
        files.forEach(f => tbody.appendChild(buildFileRow(f)));
        table.appendChild(tbody);

        filesContainer.appendChild(table);

    } catch (err) {
        clear(filesContainer);
        filesContainer.appendChild(el('div', { className: 'empty-state', text: 'Error: ' + err.message }));
    }
}

function loadEverything() {
    renderBreadcrumb();
    loadFolders();
    loadFiles();
}

uploadBtn.addEventListener('click', async () => {
    const file = fileInput.files[0];
    if (!file) {
        uploadMessage.textContent = 'Please choose a file first.';
        return;
    }

    const formData = new FormData();
    formData.append('file', file);
    if (currentFolderId) formData.append('folderId', currentFolderId);

    uploadMessage.textContent = 'Uploading...';

    try {
        const token = getToken();
        const response = await fetch('/api/files/upload', {
            method: 'POST',
            headers: { 'Authorization': 'Bearer ' + token },
            body: formData
        });
        const data = await response.json();

        if (!response.ok) throw new Error(data.message || 'Upload failed');

        uploadMessage.textContent = '✅ Uploaded: ' + data.originalName;
        fileInput.value = '';
        loadFiles();

    } catch (err) {
        uploadMessage.textContent = '❌ ' + err.message;
    }
});

async function downloadFile(id, filename) {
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
}

async function deleteFile(id) {
    if (!confirm('Move this file to Trash?')) return;
    const response = await authFetch('/api/files/' + id, { method: 'DELETE' });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Delete failed', 'error'); return; }
    showToast('Moved to Trash.', 'success');
    loadFiles();
}

function newVersion(id) {
    // Create a temporary hidden file picker, then upload the chosen file
    // as a NEW VERSION of this file (the old content is kept).
    const picker = document.createElement('input');
    picker.type = 'file';
    picker.onchange = async () => {
        const file = picker.files[0];
        if (!file) return;

        const formData = new FormData();
        formData.append('file', file);

        const response = await fetch('/api/files/' + id + '/versions', {
            method: 'POST',
            headers: { 'Authorization': 'Bearer ' + getToken() },
            body: formData
        });
        const data = await response.json();
        if (!response.ok) { showToast(data.message || 'Upload failed', 'error'); return; }
        showToast('Uploaded as version ' + data.currentVersion + '.', 'success');
        loadFiles();
    };
    picker.click();
}

async function showVersions(id) {
    const response = await authFetch('/api/files/' + id + '/versions');
    const versions = await response.json();
    if (!response.ok) { showToast(versions.message || 'Could not load versions', 'error'); return; }

    const lines = versions.map(v =>
        'Version ' + v.versionNumber + '  |  ' + formatSize(v.size) + '  |  ' +
        new Date(v.createdAt).toLocaleString() + '  |  ID ' + v.id);

    const input = prompt(
        'Version history (newest first):\n\n' + lines.join('\n') +
        '\n\nTo restore one, type its ID. Leave blank to cancel.');
    if (!input || !input.trim()) return;

    const restoreResponse = await authFetch(
        '/api/files/' + id + '/versions/' + encodeURIComponent(input.trim()) + '/restore', { method: 'POST' });
    const data = await restoreResponse.json();
    if (!restoreResponse.ok) { showToast(data.message || 'Restore failed', 'error'); return; }
    showToast('Restored to version ' + data.currentVersion + '.', 'success');
    loadFiles();
}

async function shareFile(id) {
    const choice = prompt('Share with a FileSphere user\'s email, or type "link" for a shareable link:');
    if (!choice) return;

    let body;
    if (choice.trim().toLowerCase() === 'link') {
        const days = prompt('Link valid for how many days? (default 7, max 30)', '7');
        const expiryMinutes = days ? Number(days) * 24 * 60 : null;
        body = { shareType: 'LINK', expiryMinutes };
    } else {
        body = { shareType: 'USER', targetEmail: choice.trim(), permission: 'VIEWER' };
    }

    const response = await authFetch('/api/files/' + id + '/share', {
        method: 'POST',
        body: JSON.stringify(body)
    });
    const data = await response.json();

    if (!response.ok) {
        showToast(data.message || 'Sharing failed', 'error');
        return;
    }

    if (data.shareType === 'LINK') {
        const url = window.location.origin + '/api/shared/links/' + data.shareToken;
        prompt('Share this link (expires ' + new Date(data.expiresAt).toLocaleString() + '):', url);
    } else {
        showToast('Shared with ' + data.sharedWithEmail + ' as ' + data.permission + '.', 'success');
    }
}

async function moveFile(id) {
    const input = prompt('Enter destination folder ID (leave blank for My Drive root):');
    if (input === null) return; // cancelled
    const trimmed = input.trim();
    if (trimmed !== '' && !/^\d+$/.test(trimmed)) {
        showToast('Folder ID must be a number.', 'error');
        return;
    }
    const folderId = trimmed === '' ? null : Number(trimmed);

    const response = await authFetch('/api/files/' + id + '/move', {
        method: 'PUT',
        body: JSON.stringify({ folderId })
    });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Move failed', 'error'); return; }
    showToast('File moved.', 'success');
    loadFiles();
}

document.getElementById('new-folder-btn').addEventListener('click', async () => {
    const name = prompt('Folder name:');
    if (!name || !name.trim()) return;

    const response = await authFetch('/api/folders', {
        method: 'POST',
        body: JSON.stringify({ name: name.trim(), parentFolderId: currentFolderId })
    });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Could not create folder', 'error'); return; }
    showToast('Folder created.', 'success');
    loadFolders();
});

async function renameFolder(id, oldName) {
    const name = prompt('New folder name:', oldName);
    if (!name || !name.trim() || name.trim() === oldName) return;

    const response = await authFetch('/api/folders/' + id, {
        method: 'PUT',
        body: JSON.stringify({ name: name.trim() })
    });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Rename failed', 'error'); return; }
    showToast('Folder renamed.', 'success');
    loadFolders();
}

async function deleteFolder(id) {
    if (!confirm('Delete this folder? (Only works if it is empty)')) return;

    const response = await authFetch('/api/folders/' + id, { method: 'DELETE' });
    const data = await response.json();
    if (!response.ok) { showToast(data.message || 'Delete failed', 'error'); return; }
    showToast('Folder deleted.', 'success');
    loadFolders();
}

searchInput.addEventListener('input', () => loadFiles());
typeFilter.addEventListener('change', () => loadFiles());
sortBy.addEventListener('change', () => loadFiles());
sortDir.addEventListener('change', () => loadFiles());

loadEverything();
