// Builds the left sidebar into <div id="sidebar"></div>, highlighting the
// current page. Kept in one place so every page's navigation stays
// consistent, instead of copy-pasted (and drifting) markup per page.
function renderSidebar(activePage) {
    const sidebar = document.getElementById('sidebar');
    if (!sidebar) return;

    const links = [
        { href: 'dashboard.html', label: '📊 Dashboard', key: 'dashboard' },
        { href: 'files.html', label: '📁 My Files', key: 'files' },
        { href: 'shared.html', label: '🔗 Shared with me', key: 'shared' },
        { href: 'trash.html', label: '🗑 Trash', key: 'trash' },
        { href: 'activity.html', label: '🕒 Activity', key: 'activity' },
        { href: 'profile.html', label: '👤 Profile', key: 'profile' }
    ];

    const user = getCurrentUser();

    const brand = document.createElement('div');
    brand.className = 'sidebar-brand';
    brand.textContent = '☁️ FileSphere';
    sidebar.appendChild(brand);

    if (user) {
        const who = document.createElement('div');
        who.className = 'sidebar-user';
        who.textContent = user.name;
        sidebar.appendChild(who);
    }

    const nav = document.createElement('nav');
    links.forEach(l => {
        const a = document.createElement('a');
        a.href = l.href;
        a.textContent = l.label;
        a.className = 'sidebar-link' + (l.key === activePage ? ' active' : '');
        nav.appendChild(a);
    });
    sidebar.appendChild(nav);

    const logoutBtn = document.createElement('button');
    logoutBtn.textContent = 'Logout';
    logoutBtn.className = 'sidebar-logout';
    logoutBtn.addEventListener('click', async () => {
        try {
            await authFetch('/api/auth/logout', { method: 'POST' });
        } finally {
            clearSession();
            window.location.href = 'login.html';
        }
    });
    sidebar.appendChild(logoutBtn);
}
