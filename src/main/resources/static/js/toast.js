// Lightweight toast notifications. alert()/confirm() are still used for
// things that need the user to make a decision (they block correctly),
// but plain success/error notices use this instead so multiple actions
// don't interrupt the user one dialog at a time.
function showToast(message, type) {
    let container = document.getElementById('toast-container');
    if (!container) {
        container = document.createElement('div');
        container.id = 'toast-container';
        document.body.appendChild(container);
    }

    const toast = document.createElement('div');
    toast.className = 'toast ' + (type || 'info');
    toast.textContent = message; // textContent only -- never innerHTML here
    container.appendChild(toast);

    setTimeout(() => {
        toast.classList.add('toast-out');
        setTimeout(() => toast.remove(), 300);
    }, 3000);
}
