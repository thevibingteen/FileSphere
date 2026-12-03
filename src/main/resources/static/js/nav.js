// Shared workspace navigation, SVG icon helpers, safe DOM builders, and modals.

const FS_SVG_NS = 'http://www.w3.org/2000/svg';
let fsLogoSeq = 0;

const FS_ICON_PATHS = {
    logo: [
        ['path', { d: 'M6.5 18.5h11a4 4 0 0 0 .6-7.95A5.5 5.5 0 0 0 7.4 9.1 4.2 4.2 0 0 0 6.5 18.5Z', stroke: 'none' }],
    ],
    dashboard: [
        ['rect', { x: '3', y: '3', width: '7', height: '9', rx: '2' }],
        ['rect', { x: '14', y: '3', width: '7', height: '5', rx: '2' }],
        ['rect', { x: '14', y: '12', width: '7', height: '9', rx: '2' }],
        ['rect', { x: '3', y: '16', width: '7', height: '5', rx: '2' }],
    ],
    files: [
        ['path', { d: 'M3 7a2 2 0 0 1 2-2h4.2l2 2H19a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2Z' }],
    ],
    shared: [
        ['path', { d: 'M10 13a5 5 0 0 0 7.54.54l2.92-2.92a5 5 0 0 0-7.07-7.07l-1.72 1.71' }],
        ['path', { d: 'M14 11a5 5 0 0 0-7.54-.54l-2.92 2.92a5 5 0 0 0 7.07 7.07l1.71-1.71' }],
    ],
    trash: [
        ['polyline', { points: '3 6 5 6 21 6' }],
        ['path', { d: 'M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6' }],
        ['path', { d: 'M10 11v6' }],
        ['path', { d: 'M14 11v6' }],
        ['path', { d: 'M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2' }],
    ],
    activity: [
        ['circle', { cx: '12', cy: '12', r: '9' }],
        ['polyline', { points: '12 7 12 12 15.5 14' }],
    ],
    profile: [
        ['path', { d: 'M20 21a8 8 0 1 0-16 0' }],
        ['circle', { cx: '12', cy: '8', r: '4' }],
    ],
    logout: [
        ['path', { d: 'M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4' }],
        ['polyline', { points: '16 17 21 12 16 7' }],
        ['line', { x1: '21', y1: '12', x2: '9', y2: '12' }],
    ],
    menu: [
        ['line', { x1: '3', y1: '6', x2: '21', y2: '6' }],
        ['line', { x1: '3', y1: '12', x2: '21', y2: '12' }],
        ['line', { x1: '3', y1: '18', x2: '21', y2: '18' }],
    ],
    edit: [
        ['path', { d: 'M12 20h9' }],
        ['path', { d: 'M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z' }],
    ],
    download: [
        ['path', { d: 'M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4' }],
        ['polyline', { points: '7 10 12 15 17 10' }],
        ['line', { x1: '12', y1: '15', x2: '12', y2: '3' }],
    ],
    upload: [
        ['path', { d: 'M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4' }],
        ['polyline', { points: '17 8 12 3 7 8' }],
        ['line', { x1: '12', y1: '3', x2: '12', y2: '15' }],
    ],
    emptyCloud: [
        ['path', { d: 'M6.5 18.5h11a4 4 0 0 0 .6-7.95A5.5 5.5 0 0 0 7.4 9.1 4.2 4.2 0 0 0 6.5 18.5Z' }],
        ['polyline', { points: '9 14 12 11 15 14' }],
        ['line', { x1: '12', y1: '11', x2: '12', y2: '17' }],
    ],
    warning: [
        ['path', { d: 'M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0Z' }],
        ['line', { x1: '12', y1: '9', x2: '12', y2: '13' }],
        ['line', { x1: '12', y1: '17', x2: '12.01', y2: '17' }],
    ],
    shield: [
        ['path', { d: 'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10Z' }],
        ['path', { d: 'm9 12 2 2 4-4' }],
    ],
    recovery: [
        ['path', { d: 'M3 12a9 9 0 1 0 3-6.7L3 8' }],
        ['polyline', { points: '3 3 3 8 8 8' }],
        ['path', { d: 'm10 12.5 2 2 4-4' }],
    ],
};

function fsIcon(name, size = 18) {
    const svg = document.createElementNS(FS_SVG_NS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('width', String(size));
    svg.setAttribute('height', String(size));
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '1.8');
    svg.setAttribute('stroke-linecap', 'round');
    svg.setAttribute('stroke-linejoin', 'round');
    svg.setAttribute('aria-hidden', 'true');

    let isLogoMark = false;
    if (name === 'logo') {
        isLogoMark = true;
    }

    const shapes = FS_ICON_PATHS[name] || FS_ICON_PATHS.files;
    for (const [tag, attrs] of shapes) {
        const node = document.createElementNS(FS_SVG_NS, tag);
        for (const [k, v] of Object.entries(attrs)) {
            node.setAttribute(k, v);
        }
        if (isLogoMark) node.setAttribute('fill', '#FFFFFF');
        svg.appendChild(node);
    }
    return svg;
}

function fsEl(tag, opts = {}) {
    const node = document.createElement(tag);
    if (opts.text !== undefined) node.textContent = opts.text;
    if (opts.className) node.className = opts.className;
    if (opts.style) Object.assign(node.style, opts.style);
    if (opts.title) node.title = opts.title;
    if (opts.type) node.type = opts.type;
    if (opts.onClick) node.addEventListener('click', opts.onClick);
    return node;
}

function fsClear(container) {
    while (container && container.firstChild) {
        container.removeChild(container.firstChild);
    }
}

function fsFormatSize(bytes) {
    if (bytes === null || bytes === undefined || Number.isNaN(bytes)) return '-';
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
    return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
}

function fsEmptyState({ icon = 'emptyCloud', title, description, ctaLabel, onCta }) {
    const box = fsEl('div', { className: 'empty-state' });
    const iconBox = fsEl('div', {
        className: 'drop-zone-icon',
        style: { width: '54px', height: '54px', borderRadius: '14px' }
    });
    iconBox.appendChild(fsIcon(icon, 26));
    box.appendChild(iconBox);
    box.appendChild(fsEl('h3', { text: title }));
    if (description) box.appendChild(fsEl('p', { text: description }));
    if (ctaLabel && onCta) {
        box.appendChild(fsEl('button', {
            type: 'button',
            className: 'btn-primary',
            text: ctaLabel,
            onClick: onCta
        }));
    }
    return box;
}

function fsOpenModal({ title, buildBody, confirmText = 'Confirm', confirmClass = 'btn-primary', cancelText = 'Cancel', hideConfirm = false, onConfirm }) {
    const backdrop = fsEl('div', { className: 'modal-backdrop' });
    const card = fsEl('div', { className: 'modal-card' });
    card.setAttribute('role', 'dialog');
    card.setAttribute('aria-modal', 'true');

    const header = fsEl('div', { className: 'modal-header' });
    header.appendChild(fsEl('h3', { text: title }));
    const closeBtn = fsEl('button', { type: 'button', className: 'icon-btn', text: '✕', title: 'Close' });
    header.appendChild(closeBtn);
    card.appendChild(header);

    const body = fsEl('div', { className: 'modal-body' });
    if (buildBody) buildBody(body, close);
    card.appendChild(body);

    const footer = fsEl('div', { className: 'modal-footer' });
    const cancelBtn = fsEl('button', { type: 'button', className: 'btn-secondary', text: cancelText });
    footer.appendChild(cancelBtn);

    let confirmBtn = null;
    if (!hideConfirm) {
        confirmBtn = fsEl('button', { type: 'button', className: confirmClass, text: confirmText });
        footer.appendChild(confirmBtn);
    }
    card.appendChild(footer);
    backdrop.appendChild(card);
    document.body.appendChild(backdrop);

    function close() {
        document.removeEventListener('keydown', onKey);
        backdrop.remove();
    }

    function onKey(e) {
        if (e.key === 'Escape') close();
    }

    document.addEventListener('keydown', onKey);
    closeBtn.addEventListener('click', close);
    cancelBtn.addEventListener('click', close);
    backdrop.addEventListener('click', (e) => {
        if (e.target === backdrop) close();
    });

    if (confirmBtn && onConfirm) {
        confirmBtn.addEventListener('click', async () => {
            confirmBtn.disabled = true;
            try {
                const shouldClose = await onConfirm(close);
                if (shouldClose !== false) close();
            } finally {
                if (document.body.contains(confirmBtn)) confirmBtn.disabled = false;
            }
        });
    }

    return { close };
}

function getInitials(name) {
    if (!name || !name.trim()) return 'U';
    const parts = name.trim().split(/\s+/);
    if (parts.length === 1) return parts[0].slice(0, 2).toUpperCase();
    return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
}

function renderSidebar(activePage) {
    const sidebar = document.getElementById('sidebar');
    if (!sidebar) return;
    fsClear(sidebar);

    const linkGroups = [
        {
            heading: 'Workspace',
            items: [
                { href: 'dashboard.html', label: 'Dashboard', key: 'dashboard', icon: 'dashboard' },
                { href: 'files.html', label: 'My Files', key: 'files', icon: 'files' },
                { href: 'shared.html', label: 'Shared with me', key: 'shared', icon: 'shared' },
                { href: 'trash.html', label: 'Trash', key: 'trash', icon: 'trash' },
                { href: 'activity.html', label: 'Activity', key: 'activity', icon: 'activity' }
            ]
        },
        {
            heading: 'Security & Recovery',
            items: [
                { href: 'security.html', label: 'Security', key: 'security', icon: 'shield' },
                { href: 'recovery.html', label: 'Recovery Center', key: 'recovery', icon: 'recovery' }
            ]
        },
        {
            heading: 'Account',
            items: [
                { href: 'profile.html', label: 'Profile', key: 'profile', icon: 'profile' }
            ]
        }
    ];

    const user = getCurrentUser();

    const brand = fsEl('a', { className: 'sidebar-brand' });
    brand.href = 'index.html';
    const mark = fsEl('span', { className: 'logo-mark' });
    mark.appendChild(fsIcon('logo', 20));
    brand.appendChild(mark);
    const brandText = fsEl('span');
    brandText.appendChild(document.createTextNode('FileSphere'));
    brandText.appendChild(fsEl('span', { className: 'sidebar-brand-sub', text: 'Enterprise Cloud Storage' }));
    brand.appendChild(brandText);
    sidebar.appendChild(brand);

    if (user) {
        const who = fsEl('div', { className: 'sidebar-user' });
        who.appendChild(fsEl('div', { className: 'sidebar-avatar', text: getInitials(user.name) }));
        const meta = fsEl('div', { className: 'sidebar-user-meta' });
        meta.appendChild(fsEl('div', { className: 'sidebar-user-name', text: user.name || 'Account' }));
        if (user.email) {
            meta.appendChild(fsEl('div', { className: 'sidebar-user-email', text: user.email }));
        }
        who.appendChild(meta);
        sidebar.appendChild(who);
    }

    const nav = document.createElement('nav');
    nav.setAttribute('aria-label', 'Workspace navigation');
    linkGroups.forEach(group => {
        nav.appendChild(fsEl('div', { className: 'sidebar-section-label', text: group.heading }));
        group.items.forEach(l => {
            const a = document.createElement('a');
            a.href = l.href;
            a.className = 'sidebar-link' + (l.key === activePage ? ' active' : '');
            if (l.key === activePage) {
                a.setAttribute('aria-current', 'page');
            }
            a.appendChild(fsIcon(l.icon, 17));
            a.appendChild(fsEl('span', { text: l.label }));
            nav.appendChild(a);
        });
    });
    sidebar.appendChild(nav);

    const logoutBtn = fsEl('button', { type: 'button', className: 'sidebar-logout' });
    logoutBtn.appendChild(fsIcon('logout', 16));
    logoutBtn.appendChild(fsEl('span', { text: 'Logout' }));
    logoutBtn.addEventListener('click', async () => {
        try {
            await authFetch('/api/auth/logout', { method: 'POST' });
        } finally {
            clearSession();
            window.location.href = 'login.html';
        }
    });
    sidebar.appendChild(logoutBtn);

    // Mobile drawer header & backdrop
    const layout = sidebar.closest('.app-layout');
    if (layout && !layout.querySelector('.mobile-topbar')) {
        const backdrop = fsEl('div', { className: 'sidebar-backdrop' });
        const topbar = fsEl('header', { className: 'mobile-topbar' });

        const mobileBrand = fsEl('div', { className: 'logo' });
        const mMark = fsEl('span', { className: 'logo-mark' });
        mMark.appendChild(fsIcon('logo', 18));
        mobileBrand.appendChild(mMark);
        mobileBrand.appendChild(fsEl('span', { text: 'FileSphere' }));

        const menuBtn = fsEl('button', { type: 'button', className: 'mobile-menu-btn' });
        menuBtn.setAttribute('aria-expanded', 'false');
        menuBtn.setAttribute('aria-controls', 'sidebar');
        menuBtn.appendChild(fsIcon('menu', 16));
        menuBtn.appendChild(fsEl('span', { text: 'Menu' }));

        const toggleMenu = (open) => {
            sidebar.classList.toggle('open', open);
            backdrop.classList.toggle('open', open);
            menuBtn.setAttribute('aria-expanded', String(open));
        };

        menuBtn.addEventListener('click', () => toggleMenu(!sidebar.classList.contains('open')));
        backdrop.addEventListener('click', () => toggleMenu(false));
        sidebar.querySelectorAll('.sidebar-link').forEach(link => {
            link.addEventListener('click', () => toggleMenu(false));
        });

        topbar.appendChild(mobileBrand);
        topbar.appendChild(menuBtn);
        layout.insertBefore(topbar, layout.firstChild);
        layout.appendChild(backdrop);
    }
    if (window.FileSphereUploadManager && typeof window.FileSphereUploadManager.initDock === 'function') {
        window.FileSphereUploadManager.initDock();
    }
}

function fsIsProtectiveModeError(httpStatus, payload) {
    return Number(httpStatus) === 423
        || (payload && payload.errorCode === 'PROTECTIVE_MODE_ACTIVE');
}

function fsFormatProtectionBlockedMessage(payload, fallbackMessage) {
    if (payload && payload.message) {
        return payload.message;
    }
    return fallbackMessage
        || 'Action paused while Automatic Protective Mode is active. Review alerts in the Security Center to release protection.';
}

function fsShowProtectionBlockedFeedback(payload, fallbackMessage) {
    const msg = fsFormatProtectionBlockedMessage(payload, fallbackMessage);
    if (typeof showToast === 'function') {
        showToast(msg, 'error');
    }
    return msg;
}

async function fsFetchProtectionStatus() {
    try {
        const res = await authFetch('/api/security/protection/status');
        if (res.status === 401) {
            clearSession();
            window.location.href = 'login.html';
            return null;
        }
        if (!res.ok) return null;
        return await res.json();
    } catch (_) {
        return null;
    }
}

function fsRenderProtectionBanner(containerEl, protectionStatus, options = {}) {
    if (!containerEl) return;
    fsClear(containerEl);
    if (!protectionStatus || !protectionStatus.active) {
        containerEl.classList.add('hidden');
        return;
    }

    containerEl.classList.remove('hidden');
    const banner = fsEl('div', { className: 'protection-active-banner' });
    banner.setAttribute('role', 'alert');

    const topRow = fsEl('div', { className: 'protection-banner-head' });
    const titleWrap = fsEl('div', { className: 'protection-banner-title-wrap' });
    const iconSpan = fsEl('span', { className: 'protection-banner-icon' });
    iconSpan.appendChild(fsIcon('shield', 18));
    titleWrap.appendChild(iconSpan);

    const headingBlock = fsEl('div');
    const titleLine = fsEl('div', { className: 'protection-banner-title-row' });
    titleLine.appendChild(fsEl('strong', { text: 'Automatic Protective Mode Active' }));
    if (protectionStatus.riskScoreAtActivation != null) {
        titleLine.appendChild(fsEl('span', {
            className: 'badge danger',
            text: `Risk ${protectionStatus.riskScoreAtActivation}/100`
        }));
    }
    if (protectionStatus.triggeringAlertId != null) {
        titleLine.appendChild(fsEl('span', {
            className: 'badge warning',
            text: `Trigger Alert #${protectionStatus.triggeringAlertId}`
        }));
    }
    headingBlock.appendChild(titleLine);

    const detailMsg = fsEl('p', {
        className: 'protection-banner-text',
        text: 'Destructive operations (Move to Trash, Permanent Delete, Folder Delete, New Versions) are locked to protect your data. '
            + 'Safe actions — downloading files, restoring from Trash or version history, browsing, reviewing alerts, and unrelated new uploads — remain available.'
    });
    headingBlock.appendChild(detailMsg);
    if (protectionStatus.blockedOperationsCount > 0) {
        headingBlock.appendChild(fsEl('div', {
            className: 'protection-banner-meta muted',
            text: `Blocked high-risk attempts since activation: ${protectionStatus.blockedOperationsCount}`
        }));
    }

    titleWrap.appendChild(headingBlock);
    topRow.appendChild(titleWrap);

    if (!options.hideSecurityLink) {
        const actions = fsEl('div', { className: 'protection-banner-actions' });
        const link = fsEl('a', {
            className: 'btn-secondary protection-banner-btn',
            text: 'Review & Release in Security Center'
        });
        link.href = 'security.html';
        actions.appendChild(link);
        topRow.appendChild(actions);
    }

    banner.appendChild(topRow);
    containerEl.appendChild(banner);
}
