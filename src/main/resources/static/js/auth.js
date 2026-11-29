// Shared authentication and form helpers used across FileSphere pages.

const AUTH_TOKEN_KEY = 'filesphere_token';
const AUTH_USER_KEY = 'filesphere_user';

function saveSession(auth) {
    localStorage.setItem(AUTH_TOKEN_KEY, auth.token);
    localStorage.setItem(AUTH_USER_KEY, JSON.stringify({
        id: auth.userId,
        name: auth.name,
        email: auth.email,
        role: auth.role
    }));
}

function getToken() {
    return localStorage.getItem(AUTH_TOKEN_KEY);
}

function getCurrentUser() {
    const raw = localStorage.getItem(AUTH_USER_KEY);
    if (!raw) return null;
    try {
        return JSON.parse(raw);
    } catch (_) {
        return null;
    }
}

function clearSession() {
    localStorage.removeItem(AUTH_TOKEN_KEY);
    localStorage.removeItem(AUTH_USER_KEY);
}

function isLoggedIn() {
    return !!getToken();
}

async function authFetch(url, options = {}) {
    const token = getToken();
    const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) };
    if (token) {
        headers['Authorization'] = 'Bearer ' + token;
    }
    return fetch(url, { ...options, headers });
}

function setPasswordToggleIcon(btn, visible) {
    const svgNS = 'http://www.w3.org/2000/svg';
    while (btn.firstChild) btn.removeChild(btn.firstChild);

    const svg = document.createElementNS(svgNS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('width', '18');
    svg.setAttribute('height', '18');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '1.8');
    svg.setAttribute('stroke-linecap', 'round');
    svg.setAttribute('stroke-linejoin', 'round');
    svg.setAttribute('aria-hidden', 'true');

    if (visible) {
        const p1 = document.createElementNS(svgNS, 'path');
        p1.setAttribute('d', 'M17.94 17.94A10.94 10.94 0 0 1 12 20C5 20 1 12 1 12a21.77 21.77 0 0 1 5.06-5.94');
        const p2 = document.createElementNS(svgNS, 'path');
        p2.setAttribute('d', 'M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a21.8 21.8 0 0 1-2.16 3.19');
        const l1 = document.createElementNS(svgNS, 'line');
        l1.setAttribute('x1', '1');
        l1.setAttribute('y1', '1');
        l1.setAttribute('x2', '23');
        l1.setAttribute('y2', '23');
        svg.append(p1, p2, l1);
    } else {
        const p = document.createElementNS(svgNS, 'path');
        p.setAttribute('d', 'M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z');
        const c = document.createElementNS(svgNS, 'circle');
        c.setAttribute('cx', '12');
        c.setAttribute('cy', '12');
        c.setAttribute('r', '3');
        svg.append(p, c);
    }
    btn.appendChild(svg);
    btn.setAttribute('aria-label', visible ? 'Hide password' : 'Show password');
    btn.setAttribute('title', visible ? 'Hide password' : 'Show password');
}

function initPasswordToggles() {
    document.querySelectorAll('.password-toggle[data-target]').forEach(btn => {
        const input = document.getElementById(btn.getAttribute('data-target'));
        if (!input) return;
        setPasswordToggleIcon(btn, false);
        btn.addEventListener('click', () => {
            const show = input.type === 'password';
            input.type = show ? 'text' : 'password';
            setPasswordToggleIcon(btn, show);
        });
    });
}
