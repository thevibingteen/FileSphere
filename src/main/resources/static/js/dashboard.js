if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

function addDashboardRow(listEl, title, metaText, tagText) {
    const li = document.createElement('li');
    const left = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', minWidth: '0' } });
    if (tagText) {
        left.appendChild(fsEl('span', { className: 'badge', text: tagText }));
    }
    left.appendChild(fsEl('span', {
        text: title,
        style: { overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }
    }));
    li.appendChild(left);

    if (metaText) {
        li.appendChild(fsEl('span', { className: 'muted', text: metaText, style: { flexShrink: '0' } }));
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
            fsFormatSize(d.storageUsedBytes) + ' / ' + fsFormatSize(d.storageQuotaBytes) +
            ' (' + percent.toFixed(1) + '%)';

        document.getElementById('stat-files').textContent = d.totalFiles;
        document.getElementById('stat-folders').textContent = d.totalFolders;
        document.getElementById('stat-shared').textContent = d.sharedCount;
        document.getElementById('stat-trash').textContent = d.trashCount;

        const filesEl = document.getElementById('recent-files');
        fsClear(filesEl);
        if (d.recentFiles.length === 0) {
            addDashboardRow(filesEl, 'No files uploaded yet.');
        } else {
            d.recentFiles.forEach(f => addDashboardRow(filesEl, f.originalName, fsFormatSize(f.size)));
        }

        const activityEl = document.getElementById('recent-activity');
        fsClear(activityEl);
        if (d.recentActivity.length === 0) {
            addDashboardRow(activityEl, 'No activity recorded yet.');
        } else {
            d.recentActivity.forEach(a =>
                addDashboardRow(activityEl, a.description, new Date(a.createdAt).toLocaleString(), a.action));
        }

    } catch (err) {
        document.getElementById('storage-text').textContent = 'Error: ' + err.message;
    }
}

loadDashboard();

if (window.FileSphereUploadManager) {
    window.FileSphereUploadManager.subscribe((eventType) => {
        if (eventType === 'completed') {
            loadDashboard();
        }
    });
}
