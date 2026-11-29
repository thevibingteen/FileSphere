if (!isLoggedIn()) {
    window.location.href = 'login.html';
}

let currentPage = 0;
const pageSize = 20;

const listEl = document.getElementById('activity-list');
const pageLabel = document.getElementById('page-label');

function clear(container) {
    while (container.firstChild) container.removeChild(container.firstChild);
}

async function loadActivity() {
    clear(listEl);
    listEl.appendChild(document.createTextNode('Loading...'));

    try {
        const response = await authFetch(`/api/activity?page=${currentPage}&size=${pageSize}`);
        const items = await response.json();
        if (!response.ok) throw new Error(items.message || 'Could not load activity');

        clear(listEl);
        pageLabel.textContent = 'Page ' + (currentPage + 1);

        if (items.length === 0) {
            const li = document.createElement('li');
            li.textContent = currentPage === 0 ? 'No activity yet.' : 'No more activity.';
            listEl.appendChild(li);
            return;
        }

        items.forEach(a => {
            const li = document.createElement('li');

            const left = document.createElement('span');
            const tag = document.createElement('span');
            tag.className = 'tag';
            tag.textContent = a.action;
            left.appendChild(tag);
            left.appendChild(document.createTextNode(a.description));

            const right = document.createElement('span');
            right.className = 'muted';
            right.textContent = new Date(a.createdAt).toLocaleString();

            li.appendChild(left);
            li.appendChild(right);
            listEl.appendChild(li);
        });

    } catch (err) {
        clear(listEl);
        const li = document.createElement('li');
        li.textContent = 'Error: ' + err.message;
        listEl.appendChild(li);
    }
}

document.getElementById('prev-page').addEventListener('click', () => {
    if (currentPage > 0) {
        currentPage--;
        loadActivity();
    }
});

document.getElementById('next-page').addEventListener('click', () => {
    currentPage++;
    loadActivity();
});

loadActivity();
