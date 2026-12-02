if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

function renderDashboardUserContext() {
    const el = document.getElementById('dashboard-user-context');
    if (!el) return;
    const user = getCurrentUser();
    if (!user) {
        el.classList.add('hidden');
        return;
    }
    fsClear(el);
    el.appendChild(document.createTextNode('Signed in as '));
    el.appendChild(fsEl('strong', { text: user.name || user.email || 'Account' }));
    el.classList.remove('hidden');
}

function dashFileTypeBadge(name, contentType) {
    const ext = (name && name.includes('.')) ? name.split('.').pop().toLowerCase() : '';
    if (ext === 'pdf' || (contentType && contentType.includes('pdf'))) return { label: 'PDF', cls: 'ft-pdf' };
    if (['doc', 'docx'].includes(ext)) return { label: 'DOC', cls: 'ft-doc' };
    if (ext === 'txt') return { label: 'TXT', cls: 'ft-txt' };
    if (['jpg', 'jpeg', 'png', 'gif', 'webp'].includes(ext) || (contentType && contentType.startsWith('image/'))) return { label: 'IMG', cls: 'ft-img' };
    if (['mp4', 'mkv', 'mov', 'avi', 'webm'].includes(ext) || (contentType && contentType.startsWith('video/'))) return { label: 'VID', cls: 'ft-vid' };
    if (ext === 'zip') return { label: 'ZIP', cls: 'ft-zip' };
    return { label: (ext ? ext.slice(0, 4).toUpperCase() : 'FILE'), cls: 'ft-other' };
}

function dashIntegrityBadgeClass(status) {
    if (status === 'VERIFIED') return 'badge success';
    if (status === 'CORRUPTED') return 'badge danger';
    return 'badge warning';
}

function dashActivityBadgeClass(action) {
    if (!action) return 'badge muted';
    return 'badge';
}

function addRecentFileRow(listEl, f) {
    const li = document.createElement('li');
    const badgeMeta = dashFileTypeBadge(f.originalName, f.contentType);

    const left = fsEl('div', { className: 'dashboard-file-row' });
    left.appendChild(fsEl('span', { className: 'file-type-badge ' + badgeMeta.cls, text: badgeMeta.label, style: { width: '30px', height: '30px' } }));

    const textCol = fsEl('div', { style: { minWidth: '0', flex: '1' } });
    const titleLine = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '6px', minWidth: '0' } });
    titleLine.appendChild(fsEl('span', {
        className: 'file-title',
        text: f.originalName,
        title: f.originalName
    }));
    if (f.currentVersion != null) {
        titleLine.appendChild(fsEl('span', { className: 'badge', text: 'v' + f.currentVersion, style: { marginRight: '0', flexShrink: '0' } }));
    }
    textCol.appendChild(titleLine);

    const status = f.integrityStatus || 'UNVERIFIED';
    const subLine = fsEl('div', { className: 'muted', style: { fontSize: '11.5px', display: 'flex', alignItems: 'center', gap: '6px', marginTop: '2px' } });
    subLine.appendChild(fsEl('span', { className: dashIntegrityBadgeClass(status), text: status, style: { marginRight: '0', padding: '1px 6px' } }));
    if (f.createdAt) {
        subLine.appendChild(document.createTextNode(new Date(f.createdAt).toLocaleDateString()));
    }
    textCol.appendChild(subLine);
    left.appendChild(textCol);

    const right = fsEl('div', { className: 'dashboard-file-meta' });
    right.appendChild(fsEl('span', { text: fsFormatSize(f.size) }));
    const openLink = fsEl('a', { className: 'card-link-action', text: 'Open' });
    openLink.href = 'files.html';
    openLink.title = 'Manage "' + (f.originalName || 'file') + '" in My Files';
    right.appendChild(openLink);

    li.append(left, right);
    listEl.appendChild(li);
}

function addDashboardRow(listEl, title, metaText, tagText, badgeCls) {
    const li = document.createElement('li');
    const left = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', minWidth: '0', flex: '1' } });
    if (tagText) {
        left.appendChild(fsEl('span', { className: badgeCls || 'tag', text: tagText, style: { marginRight: '0', flexShrink: '0' } }));
    }
    left.appendChild(fsEl('span', {
        text: title,
        title: title,
        style: { overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }
    }));
    li.appendChild(left);

    if (metaText) {
        li.appendChild(fsEl('span', { className: 'muted', text: metaText, style: { flexShrink: '0', fontSize: '12px' } }));
    }
    listEl.appendChild(li);
}

async function loadDashboard() {
    try {
        const response = await authFetch('/api/dashboard');
        const d = await response.json();
        if (!response.ok) throw new Error(d.message || 'Could not load dashboard');

        const used = Number(d.storageUsedBytes || 0);
        const quota = Number(d.storageQuotaBytes || 0);
        const available = Math.max(0, quota - used);
        const percent = quota > 0 ? Math.min(100, (used / quota) * 100) : 0;

        const barEl = document.getElementById('storage-bar');
        barEl.style.width = percent.toFixed(1) + '%';
        barEl.className = 'bar-inner' + (percent >= 90 ? ' danger' : (percent >= 75 ? ' warn' : ''));

        document.getElementById('storage-text').textContent =
            fsFormatSize(used) + ' / ' + fsFormatSize(quota) + ' (' + percent.toFixed(1) + '%)';

        const usedDetailEl = document.getElementById('storage-used-detail');
        const availDetailEl = document.getElementById('storage-available-detail');
        if (usedDetailEl) {
            fsClear(usedDetailEl);
            usedDetailEl.appendChild(fsEl('strong', { text: fsFormatSize(used) }));
            usedDetailEl.appendChild(document.createTextNode(' retained across workspace & history'));
        }
        if (availDetailEl) {
            fsClear(availDetailEl);
            availDetailEl.appendChild(fsEl('strong', { text: fsFormatSize(available) }));
            availDetailEl.appendChild(document.createTextNode(' available of ' + fsFormatSize(quota)));
        }

        document.getElementById('stat-files').textContent = d.totalFiles;
        document.getElementById('stat-folders').textContent = d.totalFolders;
        document.getElementById('stat-shared').textContent = d.sharedCount;
        document.getElementById('stat-trash').textContent = d.trashCount;

        const filesEl = document.getElementById('recent-files');
        fsClear(filesEl);
        if (!d.recentFiles || d.recentFiles.length === 0) {
            addDashboardRow(filesEl, 'No files uploaded yet.');
        } else {
            d.recentFiles.forEach(f => addRecentFileRow(filesEl, f));
        }

        const activityEl = document.getElementById('recent-activity');
        fsClear(activityEl);
        if (!d.recentActivity || d.recentActivity.length === 0) {
            addDashboardRow(activityEl, 'No activity recorded yet.');
        } else {
            d.recentActivity.forEach(a =>
                addDashboardRow(
                    activityEl,
                    a.description,
                    new Date(a.createdAt).toLocaleString(),
                    a.action,
                    dashActivityBadgeClass(a.action)
                ));
        }

    } catch (err) {
        document.getElementById('storage-text').textContent = 'Error: ' + err.message;
    }
}

async function loadRecoverySummary() {
    const vCountEl = document.getElementById('rec-verified-count');
    if (!vCountEl) return;

    try {
        const res = await authFetch('/api/recovery/summary');
        if (!res.ok) return;
        const s = await res.json();

        const verified = s.verifiedCheckpoints ?? 0;
        const recoverableDeleted = s.recoverableDeletedCheckpoints ?? 0;
        const unverified = s.unverifiedCheckpoints ?? 0;
        const openInc = s.openIntegrityIncidents ?? 0;
        const corrupted = s.corruptedCheckpoints ?? 0;
        const resolvedInc = s.resolvedIntegrityIncidents ?? 0;
        const restored = s.restoredCheckpoints ?? 0;
        const total = s.totalCheckpoints ?? 0;

        vCountEl.textContent = String(verified);
        const vBadge = document.getElementById('rec-verified-badge');
        if (vBadge) {
            vBadge.className = verified > 0 ? 'badge success' : 'badge muted';
            vBadge.textContent = verified > 0 ? 'VERIFIED' : 'NONE';
        }
        const recNote = document.getElementById('rec-recoverable-note');
        if (recNote) {
            recNote.textContent = `${recoverableDeleted} deleted file(s) recoverable • ${unverified} unverified`;
        }

        const incCountEl = document.getElementById('rec-open-incidents');
        if (incCountEl) incCountEl.textContent = String(openInc);
        const incBadge = document.getElementById('rec-incidents-badge');
        if (incBadge) {
            incBadge.className = openInc > 0 ? 'badge danger' : 'badge success';
            incBadge.textContent = openInc > 0 ? 'ACTION NEEDED' : 'HEALTHY';
        }
        const corNote = document.getElementById('rec-corrupted-note');
        if (corNote) {
            corNote.textContent = `${corrupted} corrupted checkpoint(s) • ${resolvedInc} resolved incident(s)`;
        }

        const resCountEl = document.getElementById('rec-restored-count');
        if (resCountEl) resCountEl.textContent = String(restored);
        const totNote = document.getElementById('rec-total-note');
        if (totNote) {
            totNote.textContent = `Total checkpoints tracked: ${total}`;
        }
    } catch (_) {
        // Non-blocking secondary summary card
    }
}

renderDashboardUserContext();
loadDashboard();
loadRecoverySummary();

if (window.FileSphereSecurityMonitor && typeof window.FileSphereSecurityMonitor.mount === 'function') {
    window.FileSphereSecurityMonitor.mount({
        containerId: 'security-monitoring-section',
        pageSize: 5,
        compact: true
    });
}

if (window.FileSphereUploadManager) {
    window.FileSphereUploadManager.subscribe((eventType) => {
        if (eventType === 'completed') {
            loadDashboard();
            loadRecoverySummary();
        }
    });
}
