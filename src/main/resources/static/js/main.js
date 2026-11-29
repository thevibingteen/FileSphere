// This runs as soon as index.html loads.
// It calls our backend REST API (/api/health) and shows the result on screen.
// This proves the frontend (HTML/JS) can successfully talk to the
// Spring Boot backend, which is the core architecture of this whole project.

fetch('/api/health')
    .then(response => {
        if (!response.ok) {
            throw new Error('Server responded with status ' + response.status);
        }
        return response.json();
    })
    .then(data => {
        const statusEl = document.getElementById('status-text');
        statusEl.textContent = '✅ ' + data.message + ' (checked at ' + data.timestamp + ')';
        statusEl.classList.add('ok');
    })
    .catch(error => {
        const statusEl = document.getElementById('status-text');
        statusEl.textContent = '❌ Could not reach backend: ' + error.message;
        statusEl.classList.add('fail');
    });
