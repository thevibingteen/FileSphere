if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

function formatSize(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
    return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
}

// Build text from DOM nodes (textContent) rather than innerHTML, so file
// names and descriptions can never inject HTML into the page.
function addListItem(listEl, text, subText) {
    const li = document.createElement('li');
    li.textContent = text;
    if (subText) {
        const span = document.createElement('span');
        span.className = 'muted';
        span.textContent = '  ' + subText;
        li.appendChild(span);
    }
    listEl.appendChild(li);
}

async function loadDashboard() {
    try {
        const response = await authFetch('/api/dashboard');
        const d = await response.json();
        if (!response.ok) throw new Error(d.message || 'Could not load dashboard');

        const percent = d.storageQuotaBytes > 0
            ? Math.min(100, (d.storageUsedBytes / d.storageQuotaBytes) * 100)
            : 0;
        document.getElementById('storage-bar').style.width = percent.toFixed(1) + '%';
        document.getElementById('storage-text').textContent =
            formatSize(d.storageUsedBytes) + ' / ' + formatSize(d.storageQuotaBytes) +
            ' (' + percent.toFixed(1) + '%)';

        document.getElementById('stat-files').textContent = d.totalFiles;
        document.getElementById('stat-folders').textContent = d.totalFolders;
        document.getElementById('stat-shared').textContent = d.sharedCount;
        document.getElementById('stat-trash').textContent = d.trashCount;

        const filesEl = document.getElementById('recent-files');
        filesEl.innerHTML = '';
        if (d.recentFiles.length === 0) addListItem(filesEl, 'No files yet.');
        d.recentFiles.forEach(f => addListItem(filesEl, f.originalName, formatSize(f.size)));

        const activityEl = document.getElementById('recent-activity');
        activityEl.innerHTML = '';
        if (d.recentActivity.length === 0) addListItem(activityEl, 'No activity yet.');
        d.recentActivity.forEach(a =>
            addListItem(activityEl, a.description, new Date(a.createdAt).toLocaleString()));

    } catch (err) {
        document.getElementById('storage-text').textContent = 'Error: ' + err.message;
    }
}

loadDashboard();
