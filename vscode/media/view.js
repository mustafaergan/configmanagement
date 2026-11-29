// Script of the "MyDebug Config" view. It only renders the state the extension sends and reports clicks back;
// masked values never reach this page.
(function () {
    'use strict';
    const vscode = acquireVsCodeApi();
    const $ = id => document.getElementById(id);
    const columns = ['key', 'file', 'source', 'value'];
    let state = null;
    let sort = { column: -1, ascending: true };

    function fill(select, items, selected) {
        select.textContent = '';
        for (const item of items) {
            const option = document.createElement('option');
            option.value = item;
            option.textContent = item;
            option.selected = item === selected;
            select.appendChild(option);
        }
        select.disabled = items.length === 0;
    }

    function render() {
        if (!state) return;
        $('branch').textContent = 'Branch: ' + state.branch;
        fill($('env'), state.envs, state.env);
        fill($('instance'), state.instances, state.instance);
        $('showValues').checked = state.showValues;
        $('status').textContent = state.status || ' ';

        let rows = state.rows.slice();
        if (sort.column >= 0) {
            const field = columns[sort.column];
            rows.sort((a, b) => {
                const x = a[field].toLowerCase();
                const y = b[field].toLowerCase();
                return (x < y ? -1 : x > y ? 1 : 0) * (sort.ascending ? 1 : -1);
            });
        }
        const body = $('rows');
        body.textContent = '';
        for (const row of rows) {
            const tr = document.createElement('tr');
            for (const field of columns) {
                const td = document.createElement('td');
                td.textContent = row[field];
                if (field === 'source') td.className = 'src-' + row.kind;
                if (field === 'value') td.className = 'value';
                tr.appendChild(td);
            }
            body.appendChild(tr);
        }
        $('empty').hidden = rows.length > 0;
        document.querySelectorAll('th').forEach((th, i) => {
            th.setAttribute('aria-sort', sort.column !== i ? 'none' : sort.ascending ? 'ascending' : 'descending');
            th.textContent = th.dataset.title + (sort.column !== i ? '' : sort.ascending ? ' ▴' : ' ▾');
        });
    }

    document.querySelectorAll('button[data-cmd]').forEach(button => {
        button.addEventListener('click', () => vscode.postMessage({ type: 'command', command: button.dataset.cmd }));
    });
    $('env').addEventListener('change', e => vscode.postMessage({ type: 'env', value: e.target.value }));
    $('instance').addEventListener('change', e => vscode.postMessage({ type: 'instance', value: e.target.value }));
    $('showValues').addEventListener('change', e => vscode.postMessage({ type: 'showValues', value: e.target.checked }));
    document.querySelectorAll('th').forEach((th, i) => {
        th.addEventListener('click', () => {
            sort = sort.column === i ? (sort.ascending ? { column: i, ascending: false } : { column: -1, ascending: true }) : { column: i, ascending: true };
            render();
        });
    });
    window.addEventListener('message', event => {
        if (event.data && event.data.type === 'state') {
            state = event.data.state;
            render();
        }
    });
    vscode.postMessage({ type: 'ready' });
})();
