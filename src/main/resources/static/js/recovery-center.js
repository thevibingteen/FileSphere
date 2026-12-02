// Centralized Recovery Center UI: SHA-256 verification, protected checkpoints,
// verify-before-restore disaster recovery, integrity incidents, and recovery history.

(function () {
    function formatTs(iso) {
        if (!iso) return '-';
        const d = new Date(iso);
        return Number.isNaN(d.getTime()) ? String(iso) : d.toLocaleString();
    }

    function shortSha(sha) {
        if (!sha) return '-';
        return sha.length > 16 ? sha.slice(0, 12) + '…' + sha.slice(-8) : sha;
    }

    function integrityBadgeClass(status) {
        switch (String(status || '').toUpperCase()) {
            case 'VERIFIED':
                return 'badge success';
            case 'CORRUPTED':
                return 'badge danger';
            case 'UNVERIFIED':
            default:
                return 'badge warning';
        }
    }

    function recoveryStatusBadgeClass(status) {
        switch (String(status || '').toUpperCase()) {
            case 'ACTIVE':
                return 'badge teal';
            case 'RESTORED':
                return 'badge success';
            case 'EXPIRED':
            default:
                return 'badge muted';
        }
    }

    function auditBadgeClass(action) {
        const a = String(action || '').toUpperCase();
        if (a.includes('CORRUPTION') || a.includes('ABORTED') || a.includes('FAILED')) return 'badge danger';
        if (a.includes('RESTORE') || a.includes('PASSED') || a.includes('BASELINE')) return 'badge success';
        if (a.includes('SKIPPED')) return 'badge warning';
        return 'badge teal';
    }

    function redirectIfUnauthorized(res) {
        if (res && res.status === 401) {
            clearSession();
            window.location.href = 'login.html';
            return true;
        }
        return false;
    }

    async function parseJsonSafe(res) {
        try {
            return await res.json();
        } catch (_) {
            return {};
        }
    }

    function buildKeyValueRow(label, value, mono) {
        const row = fsEl('div', { className: 'recovery-kv-row' });
        row.appendChild(fsEl('span', { className: 'muted', text: label + ':' }));
        const val = fsEl('span', {
            className: mono ? 'mono-digest' : '',
            text: value !== null && value !== undefined && value !== '' ? String(value) : '-'
        });
        row.appendChild(val);
        return row;
    }

    function showVerificationReportModal(report, onBaselineAccepted) {
        fsOpenModal({
            title: 'SHA-256 Integrity Report — ' + (report.originalName || 'Object'),
            hideConfirm: true,
            cancelText: 'Close',
            buildBody: (body, close) => {
                const badgeWrap = fsEl('div', { style: { display: 'flex', gap: '8px', flexWrap: 'wrap', marginBottom: '12px' } });
                badgeWrap.appendChild(fsEl('span', {
                    className: integrityBadgeClass(report.integrityStatus),
                    text: report.integrityStatus || (report.verified ? 'VERIFIED' : 'UNKNOWN')
                }));
                if (report.failureReason && report.failureReason !== 'NONE') {
                    badgeWrap.appendChild(fsEl('span', { className: 'badge danger', text: report.failureReason }));
                }
                if (report.incidentId) {
                    badgeWrap.appendChild(fsEl('span', { className: 'badge warning', text: 'Incident #' + report.incidentId }));
                }
                body.appendChild(badgeWrap);

                body.appendChild(fsEl('p', {
                    text: report.message || (report.verified ? 'SHA-256 verification passed.' : 'Integrity verification failed.')
                }));

                const box = fsEl('div', { className: 'recovery-kv-box' });
                box.appendChild(buildKeyValueRow('Algorithm', report.algorithm || 'SHA-256', false));
                box.appendChild(buildKeyValueRow('Expected SHA-256', report.expectedChecksum, true));
                box.appendChild(buildKeyValueRow('Computed SHA-256', report.computedChecksum, true));
                box.appendChild(buildKeyValueRow('Expected Size', report.expectedSizeBytes !== null && report.expectedSizeBytes !== undefined ? fsFormatSize(report.expectedSizeBytes) + ' (' + report.expectedSizeBytes + ' B)' : '-', false));
                box.appendChild(buildKeyValueRow('Actual Size', report.actualSizeBytes !== null && report.actualSizeBytes !== undefined ? fsFormatSize(report.actualSizeBytes) + ' (' + report.actualSizeBytes + ' B)' : '-', false));
                box.appendChild(buildKeyValueRow('Storage Object Present', report.storageObjectExists ? 'Yes' : 'No (Missing)', false));
                if (report.nativeS3ChecksumSha256) {
                    box.appendChild(buildKeyValueRow('S3 Native Checksum (' + (report.nativeS3ChecksumType || 'UNKNOWN') + ')', report.nativeS3ChecksumSha256, true));
                }
                if (report.s3ETag) {
                    box.appendChild(buildKeyValueRow('S3 ETag (not full-file SHA-256)', report.s3ETag, true));
                }
                box.appendChild(buildKeyValueRow('Verified At', formatTs(report.verifiedAt), false));
                body.appendChild(box);

                if (report.baselineRequired && report.fileId) {
                    const noteBox = fsEl('div', { className: 'protection-note-box', style: { marginTop: '12px' } });
                    noteBox.appendChild(fsEl('div', {
                        className: 'security-metric-label',
                        text: 'Establish Explicit Baseline (Legacy Item)'
                    }));
                    noteBox.appendChild(fsEl('p', {
                        className: 'muted',
                        text: 'Establishing a baseline sets the current bytes as the future integrity reference. It does not prove prior historical cleanliness.'
                    }));
                    const reasonInput = document.createElement('input');
                    reasonInput.type = 'text';
                    reasonInput.className = 'input';
                    reasonInput.placeholder = 'Confirmation reason (required)...';
                    reasonInput.style.marginTop = '8px';
                    const acceptBtn = fsEl('button', {
                        type: 'button',
                        className: 'btn-primary small',
                        text: 'Establish SHA-256 Baseline',
                        style: { marginTop: '8px' },
                        onClick: async () => {
                            const reason = reasonInput.value.trim();
                            if (!reason) {
                                showToast('Please enter a confirmation reason.', 'error');
                                return;
                            }
                            acceptBtn.disabled = true;
                            try {
                                const res = await authFetch('/api/recovery/files/' + report.fileId + '/baseline', {
                                    method: 'POST',
                                    body: JSON.stringify({ reason })
                                });
                                const payload = await parseJsonSafe(res);
                                if (!res.ok) {
                                    showToast(payload.message || 'Could not establish baseline.', 'error');
                                    return;
                                }
                                showToast('SHA-256 baseline established.', 'success');
                                close();
                                if (typeof onBaselineAccepted === 'function') onBaselineAccepted(payload);
                            } catch (_) {
                                showToast('Network error establishing baseline.', 'error');
                            } finally {
                                acceptBtn.disabled = false;
                            }
                        }
                    });
                    noteBox.append(reasonInput, acceptBtn);
                    body.appendChild(noteBox);
                }
            }
        });
    }

    function mount(options) {
        const container = document.getElementById(options.containerId);
        if (!container) return;

        const state = {
            loading: false,
            error: null,
            activeTab: 'checkpoints',
            integrityFilter: '',
            recoveryFilter: '',
            incidentFilter: 'OPEN',
            cpPage: 0,
            cpSize: 10,
            incPage: 0,
            histPage: 0,
            summary: null,
            checkpointsPage: null,
            incidentsPage: null,
            historyPage: null
        };

        async function refresh() {
            state.loading = true;
            state.error = null;
            render();
            try {
                const cpQuery = new URLSearchParams({
                    page: String(state.cpPage),
                    size: String(state.cpSize)
                });
                if (state.integrityFilter) cpQuery.set('integrityStatus', state.integrityFilter);
                if (state.recoveryFilter) cpQuery.set('recoveryStatus', state.recoveryFilter);

                const incQuery = new URLSearchParams({
                    page: String(state.incPage),
                    size: '10'
                });
                if (state.incidentFilter) incQuery.set('status', state.incidentFilter);

                const histQuery = new URLSearchParams({
                    page: String(state.histPage),
                    size: '12'
                });

                const [sumRes, cpRes, incRes, histRes] = await Promise.all([
                    authFetch('/api/recovery/summary'),
                    authFetch('/api/recovery/checkpoints?' + cpQuery.toString()),
                    authFetch('/api/recovery/incidents?' + incQuery.toString()),
                    authFetch('/api/recovery/history?' + histQuery.toString())
                ]);

                if (redirectIfUnauthorized(sumRes) || redirectIfUnauthorized(cpRes)
                        || redirectIfUnauthorized(incRes) || redirectIfUnauthorized(histRes)) {
                    return;
                }

                const [sumJson, cpJson, incJson, histJson] = await Promise.all([
                    parseJsonSafe(sumRes),
                    parseJsonSafe(cpRes),
                    parseJsonSafe(incRes),
                    parseJsonSafe(histRes)
                ]);

                if (!sumRes.ok) throw new Error(sumJson.message || 'Failed to load recovery summary.');
                if (!cpRes.ok) throw new Error(cpJson.message || 'Failed to load recovery checkpoints.');

                state.summary = sumJson;
                state.checkpointsPage = cpJson;
                if (incRes.ok) state.incidentsPage = incJson;
                if (histRes.ok) state.historyPage = histJson;
            } catch (err) {
                state.error = err.message || 'Unable to load Recovery Center data.';
            } finally {
                state.loading = false;
                render();
            }
        }

        async function verifyCheckpoint(cp) {
            try {
                const res = await authFetch('/api/recovery/checkpoints/' + cp.id + '/verify', { method: 'POST' });
                if (redirectIfUnauthorized(res)) return;
                const data = await parseJsonSafe(res);
                if (!res.ok) {
                    showToast(data.message || 'Verification failed.', 'error');
                    return;
                }
                showToast(
                    data.verified ? 'Checkpoint #' + cp.id + ' SHA-256 verified cleanly.' : 'Integrity failure detected for checkpoint #' + cp.id + '.',
                    data.verified ? 'success' : 'error'
                );
                await refresh();
                showVerificationReportModal(data, refresh);
            } catch (_) {
                showToast('Network error during SHA-256 verification.', 'error');
            }
        }

        function openRestoreModal(cp) {
            let nameInput;
            let reasonInput;
            fsOpenModal({
                title: 'Restore Verified Recovery Point',
                confirmText: 'Verify & Restore',
                confirmClass: 'btn-primary',
                buildBody: (body) => {
                    const trustRow = fsEl('div', { style: { display: 'flex', gap: '8px', flexWrap: 'wrap', marginBottom: '10px' } });
                    trustRow.appendChild(fsEl('span', { className: 'badge teal', text: cp.trustLabel || 'VERIFIED RECOVERY POINT' }));
                    trustRow.appendChild(fsEl('span', { className: 'badge success', text: 'v' + cp.versionNumber }));
                    if (cp.sourceFileDeleted) {
                        trustRow.appendChild(fsEl('span', { className: 'badge warning', text: 'Source Deleted — Re-materializes Safely' }));
                    }
                    body.appendChild(trustRow);

                    body.appendChild(fsEl('p', {
                        text: 'FileSphere will stream and verify the stored bytes against SHA-256 (' + shortSha(cp.expectedChecksum) + ') BEFORE committing restoration. Prior file versions and corrupted history remain intact for auditing.'
                    }));

                    const box = fsEl('div', { className: 'recovery-kv-box', style: { marginBottom: '12px' } });
                    box.appendChild(buildKeyValueRow('Checkpoint', '#' + cp.id + ' (' + cp.originalName + ')', false));
                    box.appendChild(buildKeyValueRow('Size', fsFormatSize(cp.sizeBytes), false));
                    box.appendChild(buildKeyValueRow('Expected SHA-256', cp.expectedChecksum, true));
                    box.appendChild(buildKeyValueRow('Folder Target', cp.sourceFolderId ? 'Original folder #' + cp.sourceFolderId + ' (falls back to root if deleted)' : 'My Drive root', false));
                    body.appendChild(box);

                    const nameLabel = fsEl('label', { text: 'Target filename (optional override)', style: { display: 'block', marginBottom: '4px', fontSize: '12.5px' } });
                    nameInput = document.createElement('input');
                    nameInput.type = 'text';
                    nameInput.className = 'input';
                    nameInput.value = cp.originalName || '';

                    const reasonLabel = fsEl('label', { text: 'Restore note (optional)', style: { display: 'block', marginTop: '10px', marginBottom: '4px', fontSize: '12.5px' } });
                    reasonInput = document.createElement('input');
                    reasonInput.type = 'text';
                    reasonInput.className = 'input';
                    reasonInput.placeholder = 'e.g., Recovering clean version after accidental overwrite';

                    body.append(nameLabel, nameInput, reasonLabel, reasonInput);
                },
                onConfirm: async () => {
                    const reqBody = {
                        targetFilename: nameInput ? nameInput.value.trim() : null,
                        reason: reasonInput ? reasonInput.value.trim() : null
                    };
                    try {
                        const res = await authFetch('/api/recovery/checkpoints/' + cp.id + '/restore', {
                            method: 'POST',
                            body: JSON.stringify(reqBody)
                        });
                        if (redirectIfUnauthorized(res)) return false;
                        const data = await parseJsonSafe(res);
                        if (!res.ok) {
                            showToast(data.message || 'Restore aborted.', 'error');
                            await refresh();
                            return false;
                        }
                        showToast(data.message || 'Verified version restored.', 'success');
                        await refresh();
                        return true;
                    } catch (_) {
                        showToast('Network error during verified restore.', 'error');
                        return false;
                    }
                }
            });
        }

        function purgeCheckpoint(cp) {
            fsOpenModal({
                title: 'Purge Recovery Checkpoint',
                confirmText: 'Purge Checkpoint',
                confirmClass: 'small btn-delete',
                buildBody: (body) => {
                    body.appendChild(fsEl('p', {
                        text: 'Mark recovery checkpoint #' + cp.id + ' ("' + cp.originalName + '" v' + cp.versionNumber + ') as expired? If no active file or other checkpoint references its storage key, the backing object will be removed. Blocked automatically if Protective Mode is ACTIVE.'
                    }));
                },
                onConfirm: async () => {
                    try {
                        const res = await authFetch('/api/recovery/checkpoints/' + cp.id, { method: 'DELETE' });
                        const data = await parseJsonSafe(res);
                        if (!res.ok) {
                            if (typeof fsIsProtectiveModeError === 'function' && fsIsProtectiveModeError(res.status, data)) {
                                fsShowProtectionBlockedFeedback(data);
                            } else {
                                showToast(data.message || 'Purge failed.', 'error');
                            }
                            return false;
                        }
                        showToast('Checkpoint purged.', 'success');
                        await refresh();
                        return true;
                    } catch (_) {
                        showToast('Network error purging checkpoint.', 'error');
                        return false;
                    }
                }
            });
        }

        async function resolveIncident(inc) {
            try {
                const res = await authFetch('/api/recovery/incidents/' + inc.id + '/resolve', {
                    method: 'POST',
                    body: JSON.stringify({ notes: 'Reviewed and resolved in Recovery Center.' })
                });
                const data = await parseJsonSafe(res);
                if (!res.ok) {
                    showToast(data.message || 'Could not resolve incident.', 'error');
                    return;
                }
                showToast('Integrity incident #' + inc.id + ' resolved.', 'success');
                await refresh();
            } catch (_) {
                showToast('Network error resolving incident.', 'error');
            }
        }

        function renderHeader() {
            const row = fsEl('div', { className: 'card-title-row security-header-row' });
            const titleGroup = fsEl('div', { className: 'security-title-group' });
            const headingWrap = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '10px', flexWrap: 'wrap' } });
            const iconBox = fsEl('span', { className: 'security-title-icon' });
            iconBox.appendChild(fsIcon('recovery', 18));
            headingWrap.appendChild(iconBox);
            headingWrap.appendChild(fsEl('h2', { text: 'SHA-256 Integrity & Disaster Recovery' }));
            if (state.summary) {
                headingWrap.appendChild(fsEl('span', {
                    className: state.summary.openIntegrityIncidents > 0 ? 'badge danger' : 'badge teal',
                    text: state.summary.openIntegrityIncidents > 0
                        ? state.summary.openIntegrityIncidents + ' Open Incident(s)'
                        : 'Integrity Guard Active'
                }));
            }
            titleGroup.appendChild(headingWrap);
            titleGroup.appendChild(fsEl('p', {
                className: 'muted',
                text: 'Uploads are verified with SHA-256 and granted VERIFIED RECOVERY POINT checkpoints only when risk score < '
                    + (state.summary ? state.summary.trustedCheckpointMaxRiskScore : 25)
                    + ' and Protective Mode is inactive.'
            }));

            const actions = fsEl('div', { className: 'security-header-actions' });
            const refreshBtn = fsEl('button', {
                type: 'button',
                className: 'small',
                text: state.loading ? 'Refreshing...' : 'Refresh',
                onClick: refresh
            });
            refreshBtn.disabled = state.loading;
            actions.appendChild(refreshBtn);
            row.append(titleGroup, actions);
            return row;
        }

        function renderSummary() {
            const s = state.summary;
            if (!s) return null;
            const grid = fsEl('div', { className: 'security-summary-grid' });

            const c1 = fsEl('div', { className: 'security-metric-card' });
            const top1 = fsEl('div', { className: 'security-metric-top' });
            top1.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Verified Recovery Points' }));
            top1.appendChild(fsEl('span', { className: 'badge success', text: 'VERIFIED' }));
            c1.append(top1,
                fsEl('div', { className: 'security-score-num', text: String(s.verifiedCheckpoints ?? 0) }),
                fsEl('div', { className: 'muted', text: `${s.recoverableDeletedCheckpoints ?? 0} deleted file(s) still recoverable • ${s.unverifiedCheckpoints ?? 0} unverified` }));
            grid.appendChild(c1);

            const c2 = fsEl('div', { className: 'security-metric-card' });
            const top2 = fsEl('div', { className: 'security-metric-top' });
            top2.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Integrity Incidents' }));
            top2.appendChild(fsEl('span', {
                className: s.openIntegrityIncidents > 0 ? 'badge danger' : 'badge muted',
                text: `${s.openIntegrityIncidents ?? 0} Open`
            }));
            c2.append(top2,
                fsEl('div', { className: 'security-score-num', text: String(s.corruptedCheckpoints ?? 0) }),
                fsEl('div', { className: 'muted', text: `corrupted checkpoint(s) • ${s.resolvedIntegrityIncidents ?? 0} resolved incident(s)` }));
            grid.appendChild(c2);

            const c3 = fsEl('div', { className: 'security-metric-card' });
            const top3 = fsEl('div', { className: 'security-metric-top' });
            top3.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Recovery Policy & History' }));
            top3.appendChild(fsEl('span', {
                className: 'badge teal',
                text: s.retainCheckpointsOnPermanentDelete ? 'Object Retention ON' : 'Retention OFF'
            }));
            c3.append(top3,
                fsEl('div', { className: 'security-score-num', text: String(s.restoredCheckpoints ?? 0) }),
                fsEl('div', { className: 'muted', text: `restored checkpoint(s) • total active: ${s.totalCheckpoints ?? 0}` }));
            grid.appendChild(c3);

            return grid;
        }

        function renderTabs() {
            const bar = fsEl('div', { className: 'security-filter-bar' });
            const tabs = fsEl('div', { className: 'security-filter-tabs' });
            [
                { key: 'checkpoints', label: 'Protected Checkpoints' },
                { key: 'incidents', label: 'Integrity Incidents' },
                { key: 'history', label: 'Recovery History' }
            ].forEach(t => {
                tabs.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'security-filter-tab' + (state.activeTab === t.key ? ' active' : ''),
                    text: t.label,
                    onClick: () => {
                        state.activeTab = t.key;
                        render();
                    }
                }));
            });
            bar.appendChild(tabs);

            if (state.activeTab === 'checkpoints') {
                const subFilters = fsEl('div', { className: 'security-filter-tabs' });
                ['', 'VERIFIED', 'UNVERIFIED', 'CORRUPTED'].forEach(st => {
                    subFilters.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'security-filter-tab' + (state.integrityFilter === st ? ' active' : ''),
                        text: st || 'All',
                        onClick: () => {
                            state.integrityFilter = st;
                            state.cpPage = 0;
                            refresh();
                        }
                    }));
                });
                bar.appendChild(subFilters);
            } else if (state.activeTab === 'incidents') {
                const subFilters = fsEl('div', { className: 'security-filter-tabs' });
                [
                    { v: 'OPEN', l: 'Open' },
                    { v: 'RESOLVED', l: 'Resolved' },
                    { v: '', l: 'All' }
                ].forEach(st => {
                    subFilters.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'security-filter-tab' + (state.incidentFilter === st.v ? ' active' : ''),
                        text: st.l,
                        onClick: () => {
                            state.incidentFilter = st.v;
                            state.incPage = 0;
                            refresh();
                        }
                    }));
                });
                bar.appendChild(subFilters);
            }
            return bar;
        }

        function renderCheckpoints() {
            const page = state.checkpointsPage;
            const list = page && Array.isArray(page.content) ? page.content : [];
            if (list.length === 0) {
                return fsEmptyState({
                    icon: 'recovery',
                    title: 'No recovery checkpoints match this filter',
                    description: 'Clean uploads created outside Protective Mode with low risk score automatically register a VERIFIED RECOVERY POINT.'
                });
            }

            const scroll = fsEl('div', { className: 'table-scroll' });
            const table = document.createElement('table');
            table.className = 'recovery-table';

            const thead = document.createElement('thead');
            const headRow = document.createElement('tr');
            ['Checkpoint & File', 'Integrity & Provenance', 'SHA-256 Digest', 'Actions'].forEach(label => {
                headRow.appendChild(fsEl('th', { text: label }));
            });
            thead.appendChild(headRow);
            table.appendChild(thead);

            const tbody = document.createElement('tbody');
            list.forEach(cp => {
                const tr = document.createElement('tr');

                // Column 1: Checkpoint ID, filename, version, size, timestamp, deletion state
                const fileTd = document.createElement('td');
                const titleLine = fsEl('div', { style: { fontWeight: '600', color: 'var(--text-main)' }, text: cp.originalName });
                const metaLine = fsEl('div', {
                    className: 'muted',
                    style: { fontSize: '12px', marginTop: '2px' },
                    text: 'Checkpoint #' + cp.id + ' • v' + cp.versionNumber + ' • ' + fsFormatSize(cp.sizeBytes) + ' • ' + formatTs(cp.createdAt)
                });
                fileTd.append(titleLine, metaLine);
                if (cp.sourceFileDeleted) {
                    const delTag = fsEl('span', { className: 'badge warning', style: { marginTop: '5px' }, text: 'Source Deleted' });
                    fileTd.appendChild(delTag);
                }
                tr.appendChild(fileTd);

                // Column 2: Integrity status, recovery status, trust label, provenance & risk score
                const statusTd = document.createElement('td');
                const badgeWrap = fsEl('div', { className: 'security-alert-badges' });
                badgeWrap.appendChild(fsEl('span', { className: integrityBadgeClass(cp.integrityStatus), text: cp.integrityStatus }));
                badgeWrap.appendChild(fsEl('span', { className: recoveryStatusBadgeClass(cp.recoveryStatus), text: cp.recoveryStatus }));
                badgeWrap.appendChild(fsEl('span', { className: 'badge', text: cp.trustLabel || 'VERIFIED RECOVERY POINT' }));
                const provLine = fsEl('div', {
                    className: 'muted',
                    style: { fontSize: '12px', marginTop: '5px' },
                    text: (cp.provenance || 'UPLOAD') + ' • Risk ' + (cp.creationRiskScore ?? 0) + '/100'
                });
                statusTd.append(badgeWrap, provLine);
                tr.appendChild(statusTd);

                // Column 3: Readable, selectable monospace SHA-256 + optional error message
                const shaTd = document.createElement('td');
                const shaEl = fsEl('div', {
                    className: 'mono-digest recovery-sha-cell',
                    text: cp.expectedChecksum || 'Unavailable'
                });
                shaTd.appendChild(shaEl);
                if (cp.lastErrorMessage) {
                    shaTd.appendChild(fsEl('div', {
                        className: 'muted',
                        style: { color: 'var(--danger)', fontSize: '12px', marginTop: '4px' },
                        text: cp.lastErrorMessage
                    }));
                }
                tr.appendChild(shaTd);

                // Column 4: Clearly separated recovery actions
                const actionsTd = document.createElement('td');
                const actionsWrap = fsEl('div', { className: 'row-actions recovery-row-actions' });
                const verifyBtn = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Verify SHA-256 Now',
                    onClick: () => verifyCheckpoint(cp)
                });
                const restoreBtn = fsEl('button', {
                    type: 'button',
                    className: 'small btn-restore',
                    text: 'Restore Verified Version',
                    onClick: () => openRestoreModal(cp)
                });
                if (cp.integrityStatus === 'CORRUPTED' || cp.recoveryStatus === 'EXPIRED') {
                    restoreBtn.disabled = true;
                    restoreBtn.title = cp.integrityStatus === 'CORRUPTED'
                        ? 'Blocked: checkpoint failed integrity check.'
                        : 'Blocked: checkpoint is expired.';
                }
                const purgeBtn = fsEl('button', {
                    type: 'button',
                    className: 'small btn-delete',
                    text: 'Purge',
                    onClick: () => purgeCheckpoint(cp)
                });
                if (cp.recoveryStatus === 'EXPIRED') {
                    purgeBtn.disabled = true;
                }
                actionsWrap.append(verifyBtn, restoreBtn, purgeBtn);
                actionsTd.appendChild(actionsWrap);
                tr.appendChild(actionsTd);

                tbody.appendChild(tr);
            });
            table.appendChild(tbody);
            scroll.appendChild(table);
            return scroll;
        }

        function renderIncidents() {
            const page = state.incidentsPage;
            const list = page && Array.isArray(page.content) ? page.content : [];
            if (list.length === 0) {
                return fsEmptyState({
                    icon: 'shield',
                    title: 'No integrity incidents found',
                    description: 'Detected SHA-256 mismatches, size tampering, or missing storage objects are persistently logged here.'
                });
            }

            const wrap = fsEl('div', { className: 'security-alerts-list' });
            list.forEach(inc => {
                const card = fsEl('div', { className: 'security-alert-card' });
                const top = fsEl('div', { className: 'security-alert-top' });
                const left = fsEl('div', { className: 'security-alert-badges' });
                left.appendChild(fsEl('span', {
                    className: inc.status === 'OPEN' ? 'badge danger' : 'badge success',
                    text: inc.status
                }));
                left.appendChild(fsEl('span', { className: 'badge warning', text: inc.failureReason }));
                left.appendChild(fsEl('span', { className: 'badge', text: inc.operation + ' (x' + inc.occurrenceCount + ')' }));
                top.appendChild(left);
                top.appendChild(fsEl('span', { className: 'muted', text: 'Incident #' + inc.id + ' • Last: ' + formatTs(inc.lastDetectedAt) }));
                card.appendChild(top);

                card.appendChild(fsEl('div', {
                    className: 'security-alert-explanation',
                    style: { fontWeight: '600', color: 'var(--text-main)' },
                    text: inc.originalName
                }));
                card.appendChild(fsEl('div', { className: 'muted', text: inc.details }));
                card.appendChild(fsEl('div', {
                    className: 'muted mono-digest',
                    style: { marginTop: '4px' },
                    text: 'Expected: ' + (inc.expectedChecksum || '-') + ' | Actual: ' + (inc.actualChecksum || '-')
                }));

                if (inc.status === 'OPEN') {
                    const footer = fsEl('div', { className: 'security-alert-actions' });
                    footer.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'small',
                        text: 'Mark Resolved',
                        onClick: () => resolveIncident(inc)
                    }));
                    card.appendChild(footer);
                } else if (inc.resolutionNotes) {
                    card.appendChild(fsEl('div', {
                        className: 'muted',
                        style: { marginTop: '4px' },
                        text: 'Resolution: ' + inc.resolutionNotes
                    }));
                }
                wrap.appendChild(card);
            });
            return wrap;
        }

        function renderHistory() {
            const page = state.historyPage;
            const list = page && Array.isArray(page.content) ? page.content : [];
            if (list.length === 0) {
                return fsEmptyState({
                    icon: 'activity',
                    title: 'No recovery activity recorded yet',
                    description: 'Checkpoint creation, SHA-256 verification, baseline acceptance, and restore events appear here.'
                });
            }

            const wrap = fsEl('div', { className: 'security-alerts-list' });
            list.forEach(item => {
                const row = fsEl('div', { className: 'security-alert-card' });
                const top = fsEl('div', { className: 'security-alert-top' });
                const left = fsEl('div', { className: 'security-alert-badges' });
                left.appendChild(fsEl('span', { className: auditBadgeClass(item.action), text: item.action }));
                if (item.integrityStatus) {
                    left.appendChild(fsEl('span', { className: integrityBadgeClass(item.integrityStatus), text: item.integrityStatus }));
                }
                if (item.checkpointId) {
                    left.appendChild(fsEl('span', { className: 'badge', text: 'Checkpoint #' + item.checkpointId }));
                }
                top.appendChild(left);
                top.appendChild(fsEl('span', { className: 'muted', text: formatTs(item.occurredAt) }));
                row.appendChild(top);
                row.appendChild(fsEl('div', { className: 'security-alert-explanation', text: item.details }));
                if (item.verifiedChecksum) {
                    row.appendChild(fsEl('div', {
                        className: 'muted mono-digest',
                        text: 'Digest: ' + item.verifiedChecksum
                    }));
                }
                wrap.appendChild(row);
            });
            return wrap;
        }

        function render() {
            fsClear(container);
            container.appendChild(renderHeader());
            const sum = renderSummary();
            if (sum) container.appendChild(sum);
            container.appendChild(renderTabs());

            if (state.loading && !state.checkpointsPage && !state.error) {
                container.appendChild(fsEl('div', {
                    className: 'security-loading-box',
                    text: 'Loading Recovery Center checkpoints and verification history...'
                }));
                return;
            }
            if (state.error) {
                const errBox = fsEl('div', { className: 'security-error-banner' });
                errBox.appendChild(fsEl('span', { text: 'Error: ' + state.error }));
                errBox.appendChild(fsEl('button', { type: 'button', className: 'small', text: 'Retry', onClick: refresh }));
                container.appendChild(errBox);
                return;
            }

            if (state.activeTab === 'checkpoints') {
                container.appendChild(renderCheckpoints());
            } else if (state.activeTab === 'incidents') {
                container.appendChild(renderIncidents());
            } else {
                container.appendChild(renderHistory());
            }
        }

        refresh();
        return { refresh };
    }

    window.FileSphereRecoveryCenter = {
        mount,
        showVerificationReportModal
    };
})();
