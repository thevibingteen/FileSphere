// Security Monitoring & Ransomware Detection UI widget (shared by dashboard.html & security.html).
// Calls authenticated backend APIs (/api/security/status, /api/security/alerts, /acknowledge, /resolve).

(function () {
    const CATEGORY_LABELS = {
        MASS_DELETION: 'Mass Deletion',
        RAPID_MODIFICATION: 'Rapid Modification',
        UNUSUAL_UPLOAD_BURST: 'Unusual Upload Burst',
        COMBINED_SUSPICIOUS_BEHAVIOUR: 'Combined Behaviour'
    };

    const OPERATION_LABELS = {
        MOVE_TO_TRASH: 'Move to Trash',
        PERMANENT_DELETE: 'Permanent Delete',
        DELETE_FOLDER: 'Delete Folder',
        BULK_DESTRUCTIVE_FOLDER_OP: 'Bulk Folder Operations',
        UPLOAD_NEW_VERSION: 'Upload New Version',
        NEW_FILE_UPLOAD: 'New File Upload'
    };

    const PERMITTED_LABELS = {
        DOWNLOAD_FILE: 'Download Files',
        RESTORE_FROM_TRASH: 'Restore from Trash',
        RESTORE_PREVIOUS_VERSION: 'Restore Previous Versions',
        BROWSE_FILES_AND_SHARED: 'Browse Files & Shared',
        REVIEW_SECURITY_ALERTS: 'Review Security Alerts',
        UPLOAD_NEW_UNRELATED_FILE: 'Upload New Unrelated Files'
    };

    const AUDIT_EVENT_LABELS = {
        PROTECTION_ACTIVATED: 'Protection Activated',
        PROTECTION_OPERATION_BLOCKED: 'High-Risk Action Blocked',
        PROTECTION_RELEASED: 'Protection Manually Released'
    };

    function formatCategoryLabel(code) {
        return CATEGORY_LABELS[code] || code || 'Unknown';
    }

    function formatOperationLabel(code) {
        return OPERATION_LABELS[code] || PERMITTED_LABELS[code] || code || 'Unknown';
    }

    function protectionBadgeClass(status) {
        switch (String(status || '').toUpperCase()) {
            case 'ACTIVE':
                return 'badge danger';
            case 'RELEASED':
                return 'badge teal';
            case 'INACTIVE':
            default:
                return 'badge success';
        }
    }

    function auditBadgeClass(eventType) {
        switch (String(eventType || '').toUpperCase()) {
            case 'PROTECTION_ACTIVATED':
                return 'badge danger';
            case 'PROTECTION_OPERATION_BLOCKED':
                return 'badge warning';
            case 'PROTECTION_RELEASED':
                return 'badge success';
            default:
                return 'badge muted';
        }
    }

    function formatWindowDuration(seconds) {
        const s = Number(seconds) || 0;
        if (s > 0 && s % 60 === 0) {
            const mins = s / 60;
            return mins + ' min (' + s + 's)';
        }
        return s + 's';
    }

    function formatTimestamp(iso) {
        if (!iso) return '-';
        const d = new Date(iso);
        return Number.isNaN(d.getTime()) ? String(iso) : d.toLocaleString();
    }

    function severityBadgeClass(severity) {
        switch (String(severity || '').toUpperCase()) {
            case 'CRITICAL':
                return 'badge security-sev-critical';
            case 'HIGH':
                return 'badge danger';
            case 'MEDIUM':
                return 'badge warning';
            case 'LOW':
            default:
                return 'badge success';
        }
    }

    function statusBadgeClass(status) {
        switch (String(status || '').toUpperCase()) {
            case 'OPEN':
                return 'badge danger';
            case 'ACKNOWLEDGED':
                return 'badge teal';
            case 'RESOLVED':
                return 'badge success';
            default:
                return 'badge muted';
        }
    }

    function riskBarLevelClass(severity) {
        return 'level-' + String(severity || 'LOW').toLowerCase();
    }

    function redirectIfUnauthorized(response) {
        if (response && response.status === 401) {
            clearSession();
            window.location.href = 'login.html';
            return true;
        }
        return false;
    }

    function buildDetailRow(label, valueNodeOrText) {
        const item = fsEl('div', { className: 'security-detail-item' });
        item.appendChild(fsEl('div', { className: 'security-detail-label', text: label }));
        if (typeof valueNodeOrText === 'string' || typeof valueNodeOrText === 'number') {
            item.appendChild(fsEl('div', { className: 'security-detail-value', text: String(valueNodeOrText) }));
        } else if (valueNodeOrText) {
            const wrap = fsEl('div', { className: 'security-detail-value' });
            wrap.appendChild(valueNodeOrText);
            item.appendChild(wrap);
        }
        return item;
    }

    function mount(options = {}) {
        const containerId = options.containerId || 'security-monitoring-section';
        const container = document.getElementById(containerId);
        if (!container) return null;

        const state = {
            page: 0,
            pageSize: options.pageSize || 5,
            historyPage: 0,
            historyPageSize: 8,
            compact: Boolean(options.compact),
            statusFilter: '',
            loading: true,
            error: null,
            statusData: null,
            protectionData: null,
            protectionHistory: null,
            alertsPage: null,
            busyAlertIds: new Set(),
            releasingProtection: false
        };

        async function parseJsonSafe(response) {
            try {
                return await response.json();
            } catch (_) {
                return {};
            }
        }

        async function performAlertTransition(alertId, actionName) {
            state.busyAlertIds.add(alertId);
            render();
            try {
                const response = await authFetch(`/api/security/alerts/${alertId}/${actionName}`, {
                    method: 'POST'
                });
                if (redirectIfUnauthorized(response)) return null;
                const payload = await parseJsonSafe(response);
                if (!response.ok) {
                    throw new Error(payload.message || `Could not ${actionName} alert.`);
                }
                if (typeof showToast === 'function') {
                    showToast(
                        actionName === 'acknowledge'
                            ? `Alert #${alertId} acknowledged.`
                            : `Alert #${alertId} resolved.`,
                        'success'
                    );
                }
                await refresh();
                return payload;
            } catch (err) {
                if (typeof showToast === 'function') {
                    showToast(err.message || 'Action failed.', 'error');
                }
                return null;
            } finally {
                state.busyAlertIds.delete(alertId);
                render();
            }
        }

        function openAlertDetailModal(alert) {
            let modalHandle = null;
            modalHandle = fsOpenModal({
                title: `Security Alert #${alert.id}`,
                cancelText: 'Close',
                hideConfirm: true,
                buildBody: (body, close) => {
                    const topBadges = fsEl('div', { className: 'security-detail-badges' });
                    topBadges.appendChild(fsEl('span', { className: severityBadgeClass(alert.severity), text: `${alert.severity} RISK` }));
                    topBadges.appendChild(fsEl('span', { className: statusBadgeClass(alert.status), text: alert.status }));
                    topBadges.appendChild(fsEl('span', { className: 'badge', text: `Score ${alert.riskScore}/100` }));
                    body.appendChild(topBadges);

                    const reasonBox = fsEl('div', { className: 'security-detail-reason' });
                    reasonBox.appendChild(fsEl('div', { className: 'security-detail-label', text: 'Detection Explanation' }));
                    reasonBox.appendChild(fsEl('p', { text: alert.explanation || '-' }));
                    body.appendChild(reasonBox);

                    const grid = fsEl('div', { className: 'security-detail-grid' });
                    const catWrap = fsEl('div', { className: 'security-cat-list' });
                    (alert.detectionCategories || []).forEach(c => {
                        catWrap.appendChild(fsEl('span', { className: 'tag', text: formatCategoryLabel(c) }));
                    });
                    grid.appendChild(buildDetailRow('Detection Categories', catWrap));
                    grid.appendChild(buildDetailRow('Suspicious Operations', `${alert.suspiciousOperationCount} (×${alert.occurrenceCount} updates)`));
                    grid.appendChild(buildDetailRow('Monitoring Window', formatWindowDuration(alert.monitoringWindowSeconds)));
                    grid.appendChild(buildDetailRow('First Detected', formatTimestamp(alert.detectedAt)));
                    grid.appendChild(buildDetailRow('Last Activity Detected', formatTimestamp(alert.lastDetectedAt)));
                    grid.appendChild(buildDetailRow('Window Interval', `${formatTimestamp(alert.windowStartAt)} — ${formatTimestamp(alert.windowEndAt)}`));
                    grid.appendChild(buildDetailRow('Deleted / Trashed Files', String(alert.deletedFilesCount ?? 0)));
                    grid.appendChild(buildDetailRow('Modified / Versioned Files', String(alert.modifiedFilesCount ?? 0)));
                    grid.appendChild(buildDetailRow('Completed Uploads', `${alert.uploadedFilesCount ?? 0} (${fsFormatSize(alert.uploadedTotalBytes ?? 0)})`));
                    grid.appendChild(buildDetailRow('Deduplication ID', alert.deduplicationKey || '-'));
                    if (alert.acknowledgedAt) {
                        grid.appendChild(buildDetailRow('Acknowledged At', formatTimestamp(alert.acknowledgedAt)));
                    }
                    if (alert.resolvedAt) {
                        grid.appendChild(buildDetailRow('Resolved At', formatTimestamp(alert.resolvedAt)));
                    }
                    body.appendChild(grid);

                    if (alert.status !== 'RESOLVED') {
                        const actionRow = fsEl('div', { className: 'security-detail-actions' });
                        if (alert.status === 'OPEN') {
                            actionRow.appendChild(fsEl('button', {
                                type: 'button',
                                className: 'btn-secondary',
                                text: 'Acknowledge Alert',
                                onClick: async () => {
                                    const updated = await performAlertTransition(alert.id, 'acknowledge');
                                    if (updated) close();
                                }
                            }));
                        }
                        actionRow.appendChild(fsEl('button', {
                            type: 'button',
                            className: 'btn-primary',
                            text: 'Resolve Alert',
                            onClick: async () => {
                                const updated = await performAlertTransition(alert.id, 'resolve');
                                if (updated) close();
                            }
                        }));
                        body.appendChild(actionRow);
                    }
                }
            });
            return modalHandle;
        }

        async function openAlertById(alertId) {
            try {
                const response = await authFetch(`/api/security/alerts/${alertId}`);
                if (redirectIfUnauthorized(response)) return;
                const payload = await parseJsonSafe(response);
                if (!response.ok) {
                    throw new Error(payload.message || 'Could not load alert details.');
                }
                openAlertDetailModal(payload);
            } catch (err) {
                if (typeof showToast === 'function') {
                    showToast(err.message || 'Could not inspect alert.', 'error');
                }
            }
        }

        function openReleaseProtectionModal(protection) {
            let confirmCheckbox = null;
            let reasonInput = null;
            let errBanner = null;

            return fsOpenModal({
                title: 'Release Automatic Protective Mode',
                confirmText: 'Confirm & Release Protection',
                confirmClass: 'btn-primary',
                cancelText: 'Cancel',
                buildBody: (body) => {
                    const notice = fsEl('div', { className: 'security-detail-reason' });
                    notice.appendChild(fsEl('div', { className: 'security-detail-label', text: 'Protection Trigger Summary' }));
                    notice.appendChild(fsEl('p', {
                        text: protection.triggerSummary
                            || 'High-risk suspicious behaviour activated Automatic Protective Mode.'
                    }));
                    body.appendChild(notice);

                    const formWrap = fsEl('div', { className: 'protection-modal-form' });
                    errBanner = fsEl('div', { className: 'protection-modal-error hidden' });
                    formWrap.appendChild(errBanner);

                    const checkLabel = fsEl('label', { className: 'protection-modal-check' });
                    confirmCheckbox = document.createElement('input');
                    confirmCheckbox.type = 'checkbox';
                    confirmCheckbox.id = 'protection-release-confirm';
                    checkLabel.appendChild(confirmCheckbox);
                    checkLabel.appendChild(fsEl('span', {
                        text: 'I have reviewed the security alerts, verified account safety, and want to re-enable destructive file operations.'
                    }));
                    formWrap.appendChild(checkLabel);

                    const reasonLabel = fsEl('label', { text: 'Verification / Release Reason (minimum 10 characters)' });
                    reasonLabel.htmlFor = 'protection-release-reason';
                    formWrap.appendChild(reasonLabel);

                    reasonInput = document.createElement('textarea');
                    reasonInput.id = 'protection-release-reason';
                    reasonInput.rows = 3;
                    reasonInput.maxLength = 500;
                    reasonInput.placeholder = 'e.g. Verified intentional cleanup after reviewing alert and rotating credentials.';
                    formWrap.appendChild(reasonInput);

                    body.appendChild(formWrap);
                },
                onConfirm: async () => {
                    const showModalError = (msg) => {
                        errBanner.textContent = msg;
                        errBanner.classList.remove('hidden');
                    };
                    errBanner.classList.add('hidden');
                    const confirmed = Boolean(confirmCheckbox && confirmCheckbox.checked);
                    const reason = reasonInput ? reasonInput.value.trim() : '';

                    if (!confirmed) {
                        showModalError('Please check the confirmation box before releasing protective mode.');
                        return false;
                    }
                    if (reason.length < 10) {
                        showModalError('Please enter a meaningful release reason (at least 10 characters).');
                        return false;
                    }

                    state.releasingProtection = true;
                    try {
                        const res = await authFetch('/api/security/protection/release', {
                            method: 'POST',
                            body: JSON.stringify({ confirmed: true, reason })
                        });
                        if (redirectIfUnauthorized(res)) return false;
                        const payload = await parseJsonSafe(res);
                        if (!res.ok) {
                            showModalError(payload.message || 'Could not release protective mode.');
                            return false;
                        }
                        if (typeof showToast === 'function') {
                            showToast('Automatic Protective Mode has been released. Normal operations restored.', 'success');
                        }
                        window.dispatchEvent(new CustomEvent('fs-protection-changed', { detail: payload }));
                        await refresh();
                        return true;
                    } catch (err) {
                        showModalError(err.message || 'Failed to release protective mode.');
                        return false;
                    } finally {
                        state.releasingProtection = false;
                    }
                }
            });
        }

        async function refresh() {
            state.loading = true;
            state.error = null;
            render();

            try {
                const query = new URLSearchParams({
                    page: String(state.page),
                    size: String(state.pageSize)
                });
                if (state.statusFilter) {
                    query.set('status', state.statusFilter);
                }

                const requests = [
                    authFetch('/api/security/status'),
                    authFetch(`/api/security/alerts?${query.toString()}`)
                ];
                if (!state.compact) {
                    const histQuery = new URLSearchParams({
                        page: String(state.historyPage),
                        size: String(state.historyPageSize)
                    });
                    requests.push(authFetch(`/api/security/protection/history?${histQuery.toString()}`));
                }

                const responses = await Promise.all(requests);
                const statusRes = responses[0];
                const alertsRes = responses[1];
                const historyRes = responses[2] || null;

                if (redirectIfUnauthorized(statusRes)
                        || redirectIfUnauthorized(alertsRes)
                        || (historyRes && redirectIfUnauthorized(historyRes))) {
                    return;
                }

                const payloads = await Promise.all([
                    parseJsonSafe(statusRes),
                    parseJsonSafe(alertsRes),
                    historyRes ? parseJsonSafe(historyRes) : Promise.resolve(null)
                ]);

                const statusJson = payloads[0];
                const alertsJson = payloads[1];
                const historyJson = payloads[2];

                if (!statusRes.ok) {
                    throw new Error(statusJson.message || 'Failed to load security status.');
                }
                if (!alertsRes.ok) {
                    throw new Error(alertsJson.message || 'Failed to load security alerts.');
                }

                state.statusData = statusJson;
                state.protectionData = statusJson.protection || null;
                state.alertsPage = alertsJson;
                if (historyRes && historyRes.ok && historyJson) {
                    state.protectionHistory = historyJson;
                }
            } catch (err) {
                state.error = err.message || 'Unable to load security monitoring data.';
            } finally {
                state.loading = false;
                render();
            }
        }

        function renderHeader() {
            const row = fsEl('div', { className: 'card-title-row security-header-row' });
            const titleGroup = fsEl('div', { className: 'security-title-group' });
            const headingWrap = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '10px', flexWrap: 'wrap' } });
            const iconBox = fsEl('span', { className: 'security-title-icon' });
            iconBox.appendChild(fsIcon('shield', 18));
            headingWrap.appendChild(iconBox);
            headingWrap.appendChild(fsEl('h2', { text: 'Security Monitoring & Ransomware Detection' }));
            headingWrap.appendChild(fsEl('span', {
                className: 'badge teal',
                text: state.statusData && !state.statusData.enabled ? 'Disabled' : 'Behaviour Engine Active'
            }));
            titleGroup.appendChild(headingWrap);
            titleGroup.appendChild(fsEl('p', {
                className: 'muted',
                text: state.statusData && state.statusData.summary
                    ? state.statusData.summary
                    : 'Deterministic rolling-window monitoring over file deletions, versions, and upload bursts.'
            }));

            const actions = fsEl('div', { className: 'security-header-actions' });
            const recoveryLink = fsEl('a', { className: 'btn-ghost', text: 'Recovery Center' });
            recoveryLink.href = 'recovery.html';
            actions.appendChild(recoveryLink);
            if (state.compact) {
                const viewLink = fsEl('a', { className: 'btn-ghost', text: 'Full Security View' });
                viewLink.href = 'security.html';
                actions.appendChild(viewLink);
            }
            const refreshBtn = fsEl('button', {
                type: 'button',
                className: 'small',
                text: state.loading ? 'Refreshing...' : 'Refresh',
                onClick: () => refresh()
            });
            refreshBtn.disabled = state.loading;
            actions.appendChild(refreshBtn);

            row.appendChild(titleGroup);
            row.appendChild(actions);
            return row;
        }

        function renderSummaryCards() {
            const d = state.statusData;
            if (!d) return null;

            const grid = fsEl('div', { className: 'security-summary-grid' });

            // Card 1: Current Risk Level & Overall Risk Score
            const riskCard = fsEl('div', { className: 'security-metric-card' });
            const riskTop = fsEl('div', { className: 'security-metric-top' });
            riskTop.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Current Risk Level' }));
            riskTop.appendChild(fsEl('span', { className: severityBadgeClass(d.riskLevel), text: d.riskLevel || 'LOW' }));
            riskCard.appendChild(riskTop);

            const scoreRow = fsEl('div', { className: 'security-score-row' });
            scoreRow.appendChild(fsEl('span', { className: 'security-score-num', text: String(d.riskScore ?? 0) }));
            scoreRow.appendChild(fsEl('span', { className: 'muted', text: '/ 100 overall risk score' }));
            riskCard.appendChild(scoreRow);

            const barOuter = fsEl('div', { className: 'security-risk-bar-outer' });
            const barInner = fsEl('div', {
                className: 'security-risk-bar-inner ' + riskBarLevelClass(d.riskLevel)
            });
            barInner.style.width = Math.max(0, Math.min(100, d.riskScore || 0)) + '%';
            barOuter.appendChild(barInner);
            riskCard.appendChild(barOuter);
            grid.appendChild(riskCard);

            // Card 2: Active Alerts Breakdown
            const alertsCard = fsEl('div', { className: 'security-metric-card' });
            const alertsTop = fsEl('div', { className: 'security-metric-top' });
            alertsTop.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Active Security Alerts' }));
            alertsTop.appendChild(fsEl('span', {
                className: d.openAlertsCount > 0 ? 'badge danger' : 'badge muted',
                text: `${d.openAlertsCount || 0} Open`
            }));
            alertsCard.appendChild(alertsTop);
            alertsCard.appendChild(fsEl('div', {
                className: 'security-score-num',
                text: String(d.activeAlertsCount ?? 0)
            }));
            alertsCard.appendChild(fsEl('div', {
                className: 'muted',
                text: `${d.acknowledgedAlertsCount ?? 0} acknowledged • ${d.resolvedAlertsCount ?? 0} resolved`
            }));
            grid.appendChild(alertsCard);

            // Card 3: Rolling Monitoring Window Telemetry
            const winCard = fsEl('div', { className: 'security-metric-card' });
            const winTop = fsEl('div', { className: 'security-metric-top' });
            winTop.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Monitoring Window' }));
            winTop.appendChild(fsEl('span', {
                className: 'badge',
                text: formatWindowDuration(d.monitoringWindowSeconds)
            }));
            winCard.appendChild(winTop);

            const m = d.windowMetrics || {};
            const winPrimary = `${m.deletedFilesCount ?? 0} del · ${m.modifiedFilesCount ?? 0} mod · ${m.uploadedFilesCount ?? 0} up`;
            winCard.appendChild(fsEl('div', { className: 'security-window-stats', text: winPrimary }));
            winCard.appendChild(fsEl('div', {
                className: 'muted',
                text: `Window score: ${d.windowRiskScore ?? 0}/100 (alert >= ${d.alertThreshold ?? 25}) • Upload volume: ${fsFormatSize(m.uploadedTotalBytes ?? 0)}`
            }));
            grid.appendChild(winCard);

            // Card 4: SHA-256 Integrity & Recovery Posture
            const intCard = fsEl('div', { className: 'security-metric-card' });
            const intTop = fsEl('div', { className: 'security-metric-top' });
            intTop.appendChild(fsEl('span', { className: 'security-metric-label', text: 'Integrity & Recovery' }));
            const openInc = Number(d.openIntegrityIncidentsCount ?? 0);
            intTop.appendChild(fsEl('span', {
                className: openInc > 0 ? 'badge danger' : 'badge success',
                text: openInc > 0 ? `${openInc} Incident(s)` : 'Intact'
            }));
            intCard.appendChild(intTop);
            intCard.appendChild(fsEl('div', {
                className: 'security-score-num',
                text: String(d.verifiedCheckpointsCount ?? 0)
            }));
            const recFoot = fsEl('div', { className: 'muted' });
            recFoot.textContent = `verified point(s) • ${d.corruptedCheckpointsCount ?? 0} corrupted `;
            const openRec = fsEl('a', { text: 'Open Recovery Center →' });
            openRec.href = 'recovery.html';
            openRec.style.color = 'var(--accent-secondary)';
            openRec.style.fontWeight = '600';
            recFoot.appendChild(openRec);
            intCard.appendChild(recFoot);
            grid.appendChild(intCard);

            return grid;
        }

        function renderFilterBar() {
            const bar = fsEl('div', { className: 'security-filter-bar' });
            const tabs = fsEl('div', { className: 'security-filter-tabs' });
            const filters = [
                { value: '', label: 'All Alerts' },
                { value: 'OPEN', label: 'Open' },
                { value: 'ACKNOWLEDGED', label: 'Acknowledged' },
                { value: 'RESOLVED', label: 'Resolved' }
            ];
            filters.forEach(f => {
                const btn = fsEl('button', {
                    type: 'button',
                    className: 'security-filter-tab' + (state.statusFilter === f.value ? ' active' : ''),
                    text: f.label,
                    onClick: () => {
                        state.statusFilter = f.value;
                        state.page = 0;
                        refresh();
                    }
                });
                tabs.appendChild(btn);
            });
            bar.appendChild(tabs);

            if (state.alertsPage) {
                const countInfo = fsEl('span', {
                    className: 'muted',
                    text: `${state.alertsPage.totalElements} alert${state.alertsPage.totalElements === 1 ? '' : 's'}`
                });
                bar.appendChild(countInfo);
            }
            return bar;
        }

        function renderAlertsBody() {
            if (state.loading && !state.alertsPage && !state.error) {
                return fsEl('div', {
                    className: 'security-loading-box',
                    text: 'Loading security status and alert history...'
                });
            }

            if (state.error) {
                const errBox = fsEl('div', { className: 'security-error-banner' });
                errBox.appendChild(fsEl('span', { text: 'Error: ' + state.error }));
                errBox.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Retry',
                    onClick: () => refresh()
                }));
                return errBox;
            }

            const page = state.alertsPage;
            const alerts = (page && Array.isArray(page.content)) ? page.content : [];

            if (alerts.length === 0) {
                const filterLabel = state.statusFilter ? state.statusFilter.toLowerCase() + ' ' : '';
                return fsEmptyState({
                    icon: 'shield',
                    title: `No ${filterLabel}security alerts`,
                    description: 'Your account is actively monitored for mass deletions, rapid file modifications, and unusual upload bursts.'
                });
            }

            const list = fsEl('div', { className: 'security-alert-list' });

            alerts.forEach(alert => {
                const isBusy = state.busyAlertIds.has(alert.id);
                const card = fsEl('article', {
                    className: 'security-alert-card severity-' + String(alert.severity || 'LOW').toLowerCase()
                });

                const top = fsEl('div', { className: 'security-alert-top' });
                const leftMeta = fsEl('div', { className: 'security-alert-badges' });
                leftMeta.appendChild(fsEl('span', {
                    className: severityBadgeClass(alert.severity),
                    text: `${alert.severity} (${alert.riskScore}/100)`
                }));
                leftMeta.appendChild(fsEl('span', {
                    className: statusBadgeClass(alert.status),
                    text: alert.status
                }));
                (alert.detectionCategories || []).forEach(cat => {
                    leftMeta.appendChild(fsEl('span', {
                        className: 'tag',
                        text: formatCategoryLabel(cat)
                    }));
                });

                const rightMeta = fsEl('div', { className: 'security-alert-meta-right' });
                rightMeta.appendChild(fsEl('span', {
                    className: 'muted',
                    text: `Alert #${alert.id} • Detected ${formatTimestamp(alert.lastDetectedAt || alert.detectedAt)}`
                }));

                top.appendChild(leftMeta);
                top.appendChild(rightMeta);
                card.appendChild(top);

                card.appendChild(fsEl('p', {
                    className: 'security-alert-reason',
                    text: alert.explanation || '-'
                }));

                const bottom = fsEl('div', { className: 'security-alert-footer' });
                const statsLine = fsEl('div', { className: 'security-alert-facts' });
                statsLine.appendChild(fsEl('span', {
                    text: `Suspicious ops: ${alert.suspiciousOperationCount}`
                }));
                statsLine.appendChild(fsEl('span', {
                    text: `Window: ${formatWindowDuration(alert.monitoringWindowSeconds)}`
                }));
                statsLine.appendChild(fsEl('span', {
                    text: `Occurrences: ${alert.occurrenceCount}`
                }));
                bottom.appendChild(statsLine);

                const actionBtns = fsEl('div', { className: 'security-alert-actions' });
                actionBtns.appendChild(fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Details',
                    onClick: () => openAlertById(alert.id)
                }));
                if (alert.status === 'OPEN') {
                    const ackBtn = fsEl('button', {
                        type: 'button',
                        className: 'small btn-download',
                        text: isBusy ? 'Working...' : 'Acknowledge',
                        onClick: () => performAlertTransition(alert.id, 'acknowledge')
                    });
                    ackBtn.disabled = isBusy;
                    actionBtns.appendChild(ackBtn);
                }
                if (alert.status !== 'RESOLVED') {
                    const resBtn = fsEl('button', {
                        type: 'button',
                        className: 'small btn-restore',
                        text: isBusy ? 'Working...' : 'Resolve',
                        onClick: () => performAlertTransition(alert.id, 'resolve')
                    });
                    resBtn.disabled = isBusy;
                    actionBtns.appendChild(resBtn);
                }
                bottom.appendChild(actionBtns);
                card.appendChild(bottom);

                list.appendChild(card);
            });

            const wrapper = fsEl('div');
            wrapper.appendChild(list);

            if (page && page.totalPages > 1) {
                const pager = fsEl('div', { className: 'security-pagination' });
                const prev = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Previous',
                    onClick: () => {
                        if (state.page > 0) {
                            state.page--;
                            refresh();
                        }
                    }
                });
                prev.disabled = !page.hasPrevious;
                const label = fsEl('span', {
                    className: 'muted',
                    text: `Page ${page.page + 1} of ${page.totalPages}`
                });
                const next = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Next',
                    onClick: () => {
                        if (page.hasNext) {
                            state.page++;
                            refresh();
                        }
                    }
                });
                next.disabled = !page.hasNext;
                pager.append(prev, label, next);
                wrapper.appendChild(pager);
            }

            return wrapper;
        }

        function renderProtectiveModeCard() {
            const p = state.protectionData;
            if (!p) return null;

            const card = fsEl('div', {
                className: 'protection-card' + (p.active ? ' is-active' : '')
            });

            const top = fsEl('div', { className: 'protection-card-top' });
            const titleBlock = fsEl('div');
            const titleLine = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } });
            titleLine.appendChild(fsEl('h3', { text: 'Automatic Protective Mode' }));
            titleLine.appendChild(fsEl('span', {
                className: protectionBadgeClass(p.status),
                text: p.status || 'INACTIVE'
            }));
            titleLine.appendChild(fsEl('span', {
                className: 'badge',
                text: `Activation Threshold >= ${p.activationRiskThreshold ?? 50}/100`
            }));
            if (p.blockedOperationsCount > 0 || p.active) {
                titleLine.appendChild(fsEl('span', {
                    className: p.blockedOperationsCount > 0 ? 'badge warning' : 'badge muted',
                    text: `${p.blockedOperationsCount ?? 0} Blocked Attempt${p.blockedOperationsCount === 1 ? '' : 's'}`
                }));
            }
            titleBlock.appendChild(titleLine);

            if (p.active) {
                titleBlock.appendChild(fsEl('p', {
                    className: 'muted',
                    style: { marginTop: '6px' },
                    text: `Activated ${formatTimestamp(p.activatedAt)} at Risk ${p.riskScoreAtActivation ?? '-'}/100. `
                        + (p.triggerSummary || '')
                }));
            } else if (p.status === 'RELEASED') {
                titleBlock.appendChild(fsEl('p', {
                    className: 'muted',
                    style: { marginTop: '6px' },
                    text: `Last episode released ${formatTimestamp(p.releasedAt)} by ${p.releasedByEmail || 'user'}`
                        + (p.releaseReason ? ` — "${p.releaseReason}"` : '')
                }));
            } else {
                titleBlock.appendChild(fsEl('p', {
                    className: 'muted',
                    style: { marginTop: '6px' },
                    text: 'Protective Mode automatically locks destructive operations whenever detected ransomware risk reaches the HIGH threshold.'
                }));
            }

            top.appendChild(titleBlock);

            if (p.triggeringAlertId != null) {
                const alertBtn = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: `Trigger Alert #${p.triggeringAlertId}`,
                    onClick: () => openAlertById(p.triggeringAlertId)
                });
                top.appendChild(alertBtn);
            }
            card.appendChild(top);

            if (p.active || !state.compact) {
                const policyGrid = fsEl('div', { className: 'protection-policy-grid' });

                const restrictedBox = fsEl('div', { className: 'protection-policy-box' });
                restrictedBox.appendChild(fsEl('div', {
                    className: 'security-detail-label',
                    text: p.active ? 'Paused While Active' : 'Restricted When Triggered'
                }));
                const rChips = fsEl('div', { className: 'protection-chips' });
                (p.restrictedOperations || []).forEach(op => {
                    rChips.appendChild(fsEl('span', { className: 'tag', text: formatOperationLabel(op) }));
                });
                restrictedBox.appendChild(rChips);
                policyGrid.appendChild(restrictedBox);

                const permittedBox = fsEl('div', { className: 'protection-policy-box' });
                permittedBox.appendChild(fsEl('div', {
                    className: 'security-detail-label',
                    text: 'Safe Operations Preserved'
                }));
                const pChips = fsEl('div', { className: 'protection-chips' });
                (p.permittedOperations || []).forEach(op => {
                    pChips.appendChild(fsEl('span', { className: 'tag', text: formatOperationLabel(op) }));
                });
                permittedBox.appendChild(pChips);
                policyGrid.appendChild(permittedBox);

                card.appendChild(policyGrid);
            }

            if (p.active) {
                const releaseBar = fsEl('div', { className: 'protection-release-bar' });
                const hintEl = fsEl('div', {
                    className: p.canRelease ? 'muted' : 'protection-release-hint',
                    text: p.canRelease
                        ? 'Alert reviewed. Confirm release in the Security Center once you have verified your files.'
                        : (p.releaseBlockedReason || 'Review the triggering alert before releasing protective mode.')
                });
                releaseBar.appendChild(hintEl);

                const btnGroup = fsEl('div', { style: { display: 'flex', gap: '8px', flexWrap: 'wrap' } });
                if (!p.alertReviewedForRelease && p.triggeringAlertId != null) {
                    btnGroup.appendChild(fsEl('button', {
                        type: 'button',
                        className: 'small btn-secondary',
                        text: `Review Alert #${p.triggeringAlertId}`,
                        onClick: () => openAlertById(p.triggeringAlertId)
                    }));
                }
                const releaseBtn = fsEl('button', {
                    type: 'button',
                    className: 'small btn-primary',
                    text: 'Release Protective Mode',
                    onClick: () => openReleaseProtectionModal(p)
                });
                releaseBtn.disabled = !p.canRelease || state.releasingProtection;
                if (!p.canRelease && p.releaseBlockedReason) {
                    releaseBtn.title = p.releaseBlockedReason;
                }
                btnGroup.appendChild(releaseBtn);

                releaseBar.appendChild(btnGroup);
                card.appendChild(releaseBar);
            }

            return card;
        }

        function renderProtectionHistorySection() {
            if (state.compact) return null;

            const section = fsEl('div', { className: 'protection-history-section' });
            const head = fsEl('div', { className: 'card-title-row' });
            head.appendChild(fsEl('h3', { text: 'Protective Mode Audit Trail' }));
            const total = state.protectionHistory ? state.protectionHistory.totalElements : 0;
            head.appendChild(fsEl('span', {
                className: 'muted',
                text: `${total} recorded transition${total === 1 ? '' : 's'}`
            }));
            section.appendChild(head);

            const page = state.protectionHistory;
            const entries = (page && Array.isArray(page.content)) ? page.content : [];
            if (entries.length === 0) {
                section.appendChild(fsEl('p', {
                    className: 'muted',
                    style: { marginTop: '8px' },
                    text: 'No protective mode activations, blocked high-risk attempts, or releases have occurred on this account.'
                }));
                return section;
            }

            const list = fsEl('div', { className: 'protection-history-list' });
            entries.forEach(item => {
                const row = fsEl('div', { className: 'protection-history-item' });
                const top = fsEl('div', { className: 'protection-history-item-top' });
                const left = fsEl('div', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } });
                left.appendChild(fsEl('span', {
                    className: auditBadgeClass(item.eventType),
                    text: AUDIT_EVENT_LABELS[item.eventType] || item.eventType
                }));
                if (item.restrictedOperation) {
                    left.appendChild(fsEl('span', {
                        className: 'tag',
                        text: formatOperationLabel(item.restrictedOperation)
                    }));
                }
                if (item.relatedAlertId != null) {
                    left.appendChild(fsEl('span', {
                        className: 'badge muted',
                        text: `Alert #${item.relatedAlertId}`
                    }));
                }
                if (item.riskScore != null) {
                    left.appendChild(fsEl('span', {
                        className: 'badge',
                        text: `Risk ${item.riskScore}/100`
                    }));
                }
                top.appendChild(left);
                top.appendChild(fsEl('span', {
                    className: 'muted',
                    text: formatTimestamp(item.occurredAt)
                }));
                row.appendChild(top);

                row.appendChild(fsEl('div', {
                    style: { fontSize: '13px', color: 'var(--text-main)' },
                    text: item.details || '-'
                }));

                const metaParts = [];
                if (item.actorEmail) metaParts.push('Actor: ' + item.actorEmail);
                if (item.targetResourceId != null) metaParts.push('Target ID: #' + item.targetResourceId);
                if (item.releaseReason) metaParts.push('Reason: ' + item.releaseReason);
                if (metaParts.length > 0) {
                    row.appendChild(fsEl('div', {
                        className: 'muted',
                        style: { fontSize: '12px', marginTop: '4px' },
                        text: metaParts.join(' • ')
                    }));
                }
                list.appendChild(row);
            });
            section.appendChild(list);

            if (page && page.totalPages > 1) {
                const pager = fsEl('div', { className: 'security-pagination' });
                const prev = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Previous',
                    onClick: () => {
                        if (state.historyPage > 0) {
                            state.historyPage--;
                            refresh();
                        }
                    }
                });
                prev.disabled = state.historyPage <= 0;
                const label = fsEl('span', {
                    className: 'muted',
                    text: `Page ${page.page + 1} of ${page.totalPages}`
                });
                const next = fsEl('button', {
                    type: 'button',
                    className: 'small',
                    text: 'Next',
                    onClick: () => {
                        if (page.page + 1 < page.totalPages) {
                            state.historyPage++;
                            refresh();
                        }
                    }
                });
                next.disabled = page.page + 1 >= page.totalPages;
                pager.append(prev, label, next);
                section.appendChild(pager);
            }

            return section;
        }

        function render() {
            fsClear(container);
            container.appendChild(renderHeader());
            if (state.protectionData && state.protectionData.active && typeof fsRenderProtectionBanner === 'function') {
                const bannerSlot = fsEl('div', { className: 'protection-banner-slot' });
                fsRenderProtectionBanner(bannerSlot, state.protectionData, { hideSecurityLink: !state.compact });
                container.appendChild(bannerSlot);
            }
            const summary = renderSummaryCards();
            if (summary) container.appendChild(summary);
            const protectionCard = renderProtectiveModeCard();
            if (protectionCard) container.appendChild(protectionCard);
            container.appendChild(renderFilterBar());
            container.appendChild(renderAlertsBody());
            const historySection = renderProtectionHistorySection();
            if (historySection) container.appendChild(historySection);
        }

        refresh();

        if (window.FileSphereUploadManager) {
            window.FileSphereUploadManager.subscribe((eventType) => {
                if (eventType === 'completed') {
                    refresh();
                }
            });
        }

        return { refresh };
    }

    window.FileSphereSecurityMonitor = { mount };
})();
