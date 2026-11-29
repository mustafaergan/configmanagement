// Script of the preview panel: reports clicks to the extension, nothing else.
(function () {
    'use strict';
    const vscode = acquireVsCodeApi();
    const send = (element) => {
        const backup = document.getElementById('backup');
        vscode.postMessage({ type: element.dataset.cmd, arg: element.dataset.arg, backup: backup ? backup.checked : false });
    };
    document.addEventListener('click', event => {
        const element = event.target.closest('[data-cmd]');
        if (element && !element.disabled) send(element);
    });
    document.addEventListener('keydown', event => {
        if (event.key !== 'Enter' && event.key !== ' ') return;
        const element = event.target.closest('tr[data-cmd]');
        if (element) {
            event.preventDefault();
            send(element);
        }
    });
})();
