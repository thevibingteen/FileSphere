// Shared authentication helpers used by every page.
// We store the JWT in localStorage. It survives page refreshes but is
// only ever readable by JavaScript running on this exact site origin.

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
    return raw ? JSON.parse(raw) : null;
}

function clearSession() {
    localStorage.removeItem(AUTH_TOKEN_KEY);
    localStorage.removeItem(AUTH_USER_KEY);
}

function isLoggedIn() {
    return !!getToken();
}

// Wrapper around fetch() that automatically attaches the JWT
// "Authorization: Bearer <token>" header when we have one. Use this
// instead of plain fetch() for any call to a protected /api/... endpoint.
async function authFetch(url, options = {}) {
    const token = getToken();
    const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) };
    if (token) {
        headers['Authorization'] = 'Bearer ' + token;
    }
    return fetch(url, { ...options, headers });
}
