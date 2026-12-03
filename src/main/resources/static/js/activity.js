if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

let currentPage = 0;
const pageSize = 20;

const listEl = document.getElementById('activity-list');
const pageLabel = document.getElementById('page-label');
const prevBtn = document.getElementById('prev-page');
const nextBtn = document.getElementById('next-page');

function actionBadgeClass(action) {
    if (!action) return 'tag';
    if (action.includes('DELETE')) return 'badge danger';
    if (action.includes('RESTORE')) return 'badge success';
    if (action.includes('SHARE')) return 'badge teal';
    return 'tag';
}

async function loadActivity() {
    fsClear(listEl);
    listEl.appendChild(fsEl('li', { text: 'Loading activity...' }));

    try {
        const response = await authFetch(`/api/activity?page=${currentPage}&size=${pageSize}`);
        const items = await response.json();
        if (!response.ok) throw new Error(items.message || 'Could not load activity');

        fsClear(listEl);
        pageLabel.textContent = 'Page ' + (currentPage + 1);
        prevBtn.disabled = currentPage === 0;
        nextBtn.disabled = items.length < pageSize;

        if (items.length === 0) {
            listEl.appendChild(fsEl('li', {
                className: 'muted',
                text: currentPage === 0 ? 'No activity yet.' : 'No further activity entries.'
            }));
            return;
        }

        items.forEach(a => {
            const li = document.createElement('li');

            const left = fsEl('span', { style: { display: 'inline-flex', alignItems: 'center', flexWrap: 'wrap', gap: '6px' } });
            left.appendChild(fsEl('span', { className: actionBadgeClass(a.action), text: a.action }));
            left.appendChild(document.createTextNode(a.description));

            const right = fsEl('span', { className: 'muted', text: new Date(a.createdAt).toLocaleString() });

            li.appendChild(left);
            li.appendChild(right);
            listEl.appendChild(li);
        });

    } catch (err) {
        fsClear(listEl);
        listEl.appendChild(fsEl('li', { text: 'Error: ' + err.message }));
    }
}

prevBtn.addEventListener('click', () => {
    if (currentPage > 0) {
        currentPage--;
        loadActivity();
    }
});

nextBtn.addEventListener('click', () => {
    currentPage++;
    loadActivity();
});

loadActivity();

if (window.FileSphereUploadManager) {
    window.FileSphereUploadManager.subscribe((eventType) => {
        if (eventType === 'completed') {
            loadActivity();
        }
    });
}
