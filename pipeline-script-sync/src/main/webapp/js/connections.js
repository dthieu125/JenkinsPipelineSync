(() => {
    const input = document.getElementById('sync-filter');
    const connection = document.getElementById('sync-connection');
    const state = document.getElementById('sync-state');
    function filter() {
        const query = input.value.toLowerCase();
        const rows = Array.from(document.querySelectorAll('#sync-links tbody tr')).filter(row => {
            const match = (!connection.value || row.cells[3].textContent === connection.value)
                && (!state.value || row.cells[4].textContent === state.value)
                && row.textContent.toLowerCase().includes(query);
            row.style.display = match ? '' : 'none';
            return match;
        });
        const unique = i => new Set(rows.map(row => row.cells[i].textContent)).size;
        const counter = document.getElementById('sync-count');
        counter.textContent = '';
        function card(title, value) {
            const box = document.createElement('span');
            box.textContent = title;
            const count = document.createElement('strong');
            count.textContent = value;
            box.appendChild(count);
            counter.appendChild(box);
        }
        card('Jobs', unique(0));
        card('Device names', unique(1));
        card('Connections', rows.length);
        ['Online', 'Unstable', 'Offline', 'Conflict', 'Pending', 'Error'].forEach(label =>
            card(label, rows.filter(row => [3, 4].some(i => row.cells[i].textContent === label)).length));
        document.getElementById('sync-empty').hidden = rows.length > 0;
    }
    input.addEventListener('input', filter);
    connection.addEventListener('change', filter);
    state.addEventListener('change', filter);
    document.getElementById('sync-refresh').addEventListener('click', () => location.reload());
    filter();
})();
