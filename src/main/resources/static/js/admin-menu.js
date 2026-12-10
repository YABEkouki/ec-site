// Feature162: one admin menu group open at a time; a click outside or Escape closes it.
(function () {
    var menus = document.querySelectorAll('.admin-menu');
    menus.forEach(function (menu) {
        menu.addEventListener('toggle', function () {
            if (!menu.open) return;
            menus.forEach(function (other) { if (other !== menu) other.open = false; });
        });
    });
    function closeAll() { menus.forEach(function (menu) { menu.open = false; }); }
    document.addEventListener('click', function (event) {
        if (!event.target.closest('.admin-menu')) closeAll();
    });
    document.addEventListener('keydown', function (event) {
        if (event.key === 'Escape') closeAll();
    });
})();
