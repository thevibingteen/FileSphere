if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

async function loadProfile() {
    const response = await authFetch('/api/users/me');
    const user = await response.json();
    if (!response.ok) {
        showToast(user.message || 'Could not load profile', 'error');
        return;
    }

    document.getElementById('info-name').textContent = user.name;
    document.getElementById('info-email').textContent = user.email;
    document.getElementById('info-role').textContent = user.role;
    document.getElementById('info-created').textContent = new Date(user.createdAt).toLocaleDateString();
    document.getElementById('name-input').value = user.name;
}

document.getElementById('save-name-btn').addEventListener('click', async () => {
    const name = document.getElementById('name-input').value.trim();
    if (!name) {
        showToast('Name cannot be blank.', 'error');
        return;
    }

    const response = await authFetch('/api/users/me', {
        method: 'PUT',
        body: JSON.stringify({ name })
    });
    const data = await response.json();

    if (!response.ok) {
        showToast(data.message || 'Update failed', 'error');
        return;
    }

    // Keep the locally cached user (used by the sidebar) in sync.
    const cached = getCurrentUser();
    if (cached) {
        cached.name = data.name;
        localStorage.setItem(AUTH_USER_KEY, JSON.stringify(cached));
    }

    showToast('Name updated.', 'success');
    loadProfile();
});

document.getElementById('change-password-btn').addEventListener('click', async () => {
    const currentPassword = document.getElementById('current-password').value;
    const newPassword = document.getElementById('new-password').value;

    if (!currentPassword || !newPassword) {
        showToast('Please fill in both password fields.', 'error');
        return;
    }

    const response = await authFetch('/api/users/me/password', {
        method: 'PUT',
        body: JSON.stringify({ currentPassword, newPassword })
    });
    const data = await response.json();

    if (!response.ok) {
        showToast(data.message || 'Password change failed', 'error');
        return;
    }

    document.getElementById('current-password').value = '';
    document.getElementById('new-password').value = '';
    showToast('Password changed successfully.', 'success');
});

loadProfile();
