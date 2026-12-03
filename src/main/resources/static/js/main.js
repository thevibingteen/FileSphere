// Calls GET /api/health on the landing page to display live backend status cleanly.

(function checkBackendHealth() {
    const statusEl = document.getElementById('status-text');
    if (!statusEl) return;

    fetch('/api/health')
        .then(response => {
            if (!response.ok) {
                throw new Error('Server responded with HTTP ' + response.status);
            }
            return response.json();
        })
        .then(data => {
            statusEl.textContent = 'System Online • ' + (data.service || 'FileSphere');
            statusEl.classList.add('ok');
        })
        .catch(() => {
            statusEl.textContent = 'Backend offline';
            statusEl.classList.add('fail');
        });
})();
