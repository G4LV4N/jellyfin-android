(() => {
    const contentEl = document.getElementById('content');
    const btnBack = document.getElementById('btnBack');
    const btnSearchToggle = document.getElementById('btnSearchToggle');
    const btnSearchClear = document.getElementById('btnSearchClear');
    const btnManage = document.getElementById('btnManage');
    const btnGoOnline = document.getElementById('btnGoOnline');
    const searchBar = document.getElementById('searchBar');
    const searchInput = document.getElementById('searchInput');
    const pendingSyncBadge = document.getElementById('pendingSyncBadge');
    const audioPlayer = document.getElementById('audioPlayer');
    const audioTitle = document.getElementById('audioTitle');
    const audioSubtitle = document.getElementById('audioSubtitle');
    const audioElement = document.getElementById('audioElement');
    const btnAudioClose = document.getElementById('btnAudioClose');

    let library = { myMedia: [], items: [], pendingSyncCount: 0, totalBytes: 0 };
    const navStack = [{ view: 'home' }];

    function escapeHtml(str) {
        return String(str || '').replace(/[&<>"']/g, ch => ({
            '&': '&amp;',
            '<': '&lt;',
            '>': '&gt;',
            '"': '&quot;',
            "'": '&#39;'
        }[ch]));
    }

    function formatBytes(bytes) {
        if (!bytes || bytes <= 0) return '0 B';
        const units = ['B', 'KB', 'MB', 'GB', 'TB'];
        const i = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
        return `${(bytes / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
    }

    function getDownloadedItems() {
        return (library.items || []).filter(i => i.status === 'DOWNLOADED');
    }

    function pushView(state) {
        navStack.push(state);
        render();
    }

    function popView() {
        if (!searchBar.classList.contains('hidden')) {
            searchBar.classList.add('hidden');
            searchInput.value = '';
            render();
            return true;
        }
        if (navStack.length > 1) {
            navStack.pop();
            render();
            return true;
        }
        return false;
    }

    // Exposed for Android BackPressInterceptor.
    window.__offlineModeHandleBack = function () {
        return popView();
    };

    window.__offlineModeRefresh = function () {
        loadLibrary();
    };

    function loadLibrary() {
        try {
            const raw = window.OfflineModeBridge ? window.OfflineModeBridge.getLibraryJson() : null;
            if (raw) {
                library = JSON.parse(raw);
            }
        } catch (err) {
            contentEl.innerHTML = `<div class="jf-empty">Could not load offline library: ${escapeHtml(err.message)}</div>`;
            return;
        }
        updateHeader();
        render();
    }

    function updateHeader() {
        btnBack.classList.toggle('hidden', navStack.length <= 1);
        if (library.pendingSyncCount > 0) {
            pendingSyncBadge.textContent = `${library.pendingSyncCount} Pending Sync`;
            pendingSyncBadge.classList.remove('hidden');
        } else {
            pendingSyncBadge.classList.add('hidden');
        }
    }

    function cardHtml(item, subtitleOverride, clickData) {
        const cover = item.coverUrl
            ? `<img src="${escapeHtml(item.coverUrl)}" loading="lazy" alt="${escapeHtml(item.title)}" />`
            : `<span>${escapeHtml(item.itemType || 'Media')}</span>`;
        const topBadge = item.isWatchedOrRead
            ? `<span class="jf-badge done">${item.category === 'Books' || item.category === 'Comics & Manga' ? 'Read' : 'Watched'}</span>`
            : (item.progressLabel ? `<span class="jf-badge">${escapeHtml(item.progressLabel)}</span>` : '');
        const syncBadge = item.pendingSync ? '<span class="jf-badge sync">Sync</span>' : '';
        const meta = subtitleOverride || item.seriesName || item.albumName || item.category || '';
        const attrs = clickData || `data-open-item="${escapeHtml(item.id)}"`;
        return `
            <div class="jf-card" ${attrs}>
                <div class="jf-cover">${cover}${topBadge}${syncBadge}</div>
                <div class="jf-card-body">
                    <div class="jf-card-title">${escapeHtml(item.title)}</div>
                    <div class="jf-card-meta">${escapeHtml(meta)}</div>
                </div>
            </div>
        `;
    }

    function groupBySeries(items) {
        const map = new Map();
        for (const item of items) {
            const key = item.seriesName || item.title;
            if (!map.has(key)) {
                map.set(key, {
                    name: key,
                    coverUrl: item.coverUrl,
                    items: []
                });
            }
            const group = map.get(key);
            if (!group.coverUrl && item.coverUrl) group.coverUrl = item.coverUrl;
            group.items.push(item);
        }
        return Array.from(map.values());
    }

    function openItem(itemId) {
        const item = (library.items || []).find(i => i.id === itemId);
        if (!item || !window.OfflineModeBridge) return;

        if (item.category === 'Music' || item.itemType === 'AUDIO') {
            const url = window.OfflineModeBridge.getAudioStreamUrl(item.id);
            if (url) {
                audioTitle.textContent = item.title;
                audioSubtitle.textContent = item.albumName || 'Offline Audio';
                audioElement.src = url;
                audioPlayer.classList.remove('hidden');
                audioElement.play().catch(() => {});
                return;
            }
        }
        window.OfflineModeBridge.openItem(item.id);
    }

    function bindCardClicks() {
        contentEl.querySelectorAll('[data-open-item]').forEach(el => {
            el.addEventListener('click', () => openItem(el.getAttribute('data-open-item')));
        });
        contentEl.querySelectorAll('[data-open-category]').forEach(el => {
            el.addEventListener('click', () => pushView({ view: 'category', category: el.getAttribute('data-open-category') }));
        });
        contentEl.querySelectorAll('[data-open-series]').forEach(el => {
            el.addEventListener('click', () => pushView({
                view: 'series',
                category: el.getAttribute('data-series-cat'),
                series: el.getAttribute('data-open-series')
            }));
        });
        contentEl.querySelectorAll('[data-delete-id]').forEach(el => {
            el.addEventListener('click', (e) => {
                e.stopPropagation();
                const id = Number(el.getAttribute('data-delete-id'));
                if (window.OfflineModeBridge && confirm('Delete this downloaded item from your device?')) {
                    window.OfflineModeBridge.deleteDownload(id);
                    setTimeout(loadLibrary, 300);
                }
            });
        });
        contentEl.querySelectorAll('[data-retry-id]').forEach(el => {
            el.addEventListener('click', (e) => {
                e.stopPropagation();
                const id = Number(el.getAttribute('data-retry-id'));
                if (window.OfflineModeBridge) {
                    window.OfflineModeBridge.retryDownload(id);
                    setTimeout(loadLibrary, 300);
                }
            });
        });
        const btnClearAll = document.getElementById('btnClearOffline');
        if (btnClearAll) {
            btnClearAll.addEventListener('click', () => {
                if (window.OfflineModeBridge && confirm('Delete ALL offline downloads from this device?')) {
                    window.OfflineModeBridge.clearOfflineLibrary();
                    setTimeout(loadLibrary, 400);
                }
            });
        }
    }

    function isBookLike(item) {
        return item.itemType === 'BOOK' || item.itemType === 'AUDIOBOOK';
    }

    function isSeriesLibrary(items) {
        return items.some(i => i.seriesName && i.seriesName.trim().length > 0);
    }

    function renderHome(downloaded) {
        if (downloaded.length === 0) {
            contentEl.innerHTML = `
                <div class="jf-empty">
                    <h2>No Offline Media Yet</h2>
                    <p>Download movies, shows, books, comics, manga, or music while online to enjoy them here without internet.</p>
                </div>
            `;
            return;
        }

        let html = '';

        // Top My Media bar (exact online server library names & order, hiding empty libraries)
        if (library.myMedia && library.myMedia.length > 0) {
            const tiles = library.myMedia.map(cat => {
                const count = downloaded.filter(i => i.category === cat).length;
                return `<div class="jf-media-tile" data-open-category="${escapeHtml(cat)}">${escapeHtml(cat)}<small>${count} item${count === 1 ? '' : 's'}</small></div>`;
            }).join('');
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">My Media</h2></div><div class="jf-media-bar">${tiles}</div></section>`;
        }

        const continueWatching = downloaded.filter(i => i.hasProgress && !isBookLike(i));
        if (continueWatching.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Continue Watching</h2></div><div class="jf-carousel">${continueWatching.map(i => cardHtml(i)).join('')}</div></section>`;
        }

        const continueReading = downloaded.filter(i => i.hasProgress && isBookLike(i));
        if (continueReading.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Continue Reading</h2></div><div class="jf-carousel">${continueReading.map(i => cardHtml(i)).join('')}</div></section>`;
        }

        // Cached Emby-style Home Screen rows filtered strictly to downloaded items (hiding empty rows)
        const favorites = downloaded.filter(i => i.isFavorite);
        if (favorites.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Favorites</h2></div><div class="jf-carousel">${favorites.map(i => cardHtml(i)).join('')}</div></section>`;
        }

        const recent = [...downloaded].sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0)).slice(0, 12);
        html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Recently Downloaded</h2></div><div class="jf-carousel">${recent.map(i => cardHtml(i)).join('')}</div></section>`;

        for (const cat of library.myMedia || []) {
            const catItems = downloaded.filter(i => i.category === cat);
            if (catItems.length === 0) continue;
            if (isSeriesLibrary(catItems)) {
                const groups = groupBySeries(catItems);
                const cards = groups.map(g => cardHtml(
                    { id: '', title: g.name, coverUrl: g.coverUrl, itemType: cat, category: cat },
                    `${g.items.length} item${g.items.length === 1 ? '' : 's'}`,
                    `data-open-series="${escapeHtml(g.name)}" data-series-cat="${escapeHtml(cat)}"`
                )).join('');
                html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(cat)}</h2><span class="jf-section-sub">${groups.length} series</span></div><div class="jf-carousel">${cards}</div></section>`;
            } else {
                html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(cat)}</h2></div><div class="jf-carousel">${catItems.map(i => cardHtml(i)).join('')}</div></section>`;
            }
        }

        contentEl.innerHTML = html;
        bindCardClicks();
    }

    function renderCategory(category, downloaded) {
        const items = downloaded.filter(i => i.category === category);
        if (isSeriesLibrary(items)) {
            const groups = groupBySeries(items);
            const cards = groups.map(g => cardHtml(
                { id: '', title: g.name, coverUrl: g.coverUrl, itemType: category, category },
                `${g.items.length} item${g.items.length === 1 ? '' : 's'}`,
                `data-open-series="${escapeHtml(g.name)}" data-series-cat="${escapeHtml(category)}"`
            )).join('');
            contentEl.innerHTML = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(category)}</h2></div><div class="jf-grid">${cards}</div></section>`;
        } else {
            contentEl.innerHTML = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(category)}</h2></div><div class="jf-grid">${items.map(i => cardHtml(i)).join('')}</div></section>`;
        }
        bindCardClicks();
    }

    function renderSeries(category, seriesName, downloaded) {
        const items = downloaded
            .filter(i => i.category === category && (i.seriesName || i.title) === seriesName)
            .sort((a, b) => ((a.seasonNumber || 0) - (b.seasonNumber || 0)) || ((a.sortOrder || a.episodeNumber || 0) - (b.sortOrder || b.episodeNumber || 0)) || a.title.localeCompare(b.title));

        let html = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(seriesName)}</h2><span class="jf-section-sub">${items.length} downloaded</span></div>`;
        if (items.some(ep => ep.itemType === 'EPISODE')) {
            const seasons = new Map();
            for (const ep of items) {
                const key = ep.seasonName || (ep.seasonNumber != null ? `Season ${ep.seasonNumber}` : 'Episodes');
                if (!seasons.has(key)) seasons.set(key, []);
                seasons.get(key).push(ep);
            }
            for (const [seasonLabel, eps] of seasons.entries()) {
                html += `<h3 class="jf-section-sub" style="margin:12px 0 8px;">${escapeHtml(seasonLabel)}</h3><div class="jf-grid">${eps.map(ep => cardHtml(ep, ep.episodeNumber != null ? `Ep ${ep.episodeNumber}` : ep.category)).join('')}</div>`;
            }
        } else {
            html += `<div class="jf-grid">${items.map(i => cardHtml(i, i.episodeNumber != null ? `#${i.episodeNumber}` : i.category)).join('')}</div>`;
        }
        html += '</section>';
        contentEl.innerHTML = html;
        bindCardClicks();
    }

    function renderManage() {
        const all = library.items || [];
        const rows = all.map(item => `
            <div class="jf-manage-row">
                <div class="jf-manage-row-info">
                    <div class="jf-manage-row-title">${escapeHtml(item.title)}</div>
                    <div class="jf-manage-row-meta">${escapeHtml(item.category)} • ${escapeHtml(item.status)} • ${formatBytes(item.sizeBytes)}</div>
                </div>
                <div class="jf-manage-actions">
                    ${item.status === 'ERROR' || item.status === 'CANCELLED' ? `<button class="jf-nav-btn" data-retry-id="${item.downloadId}">Retry</button>` : ''}
                    <button class="jf-danger-btn" data-delete-id="${item.downloadId}">Delete</button>
                </div>
            </div>
        `).join('');

        contentEl.innerHTML = `
            <section class="jf-section">
                <div class="jf-manage-summary">
                    <div>
                        <div class="jf-section-title">Offline Storage</div>
                        <div class="jf-section-sub">${all.length} item(s) • ${formatBytes(library.totalBytes)} used • ${library.pendingSyncCount} pending sync</div>
                    </div>
                    <button id="btnClearOffline" class="jf-danger-btn">Clear Offline Library</button>
                </div>
                ${rows || '<div class="jf-empty">No downloads to manage.</div>'}
            </section>
        `;
        bindCardClicks();
    }

    function renderSearch(query, downloaded) {
        const needle = query.trim().toLowerCase();
        const matches = downloaded.filter(i =>
            (i.title || '').toLowerCase().includes(needle) ||
            (i.seriesName || '').toLowerCase().includes(needle) ||
            (i.albumName || '').toLowerCase().includes(needle) ||
            (i.summary || '').toLowerCase().includes(needle) ||
            (i.genres || []).some(g => g.toLowerCase().includes(needle)) ||
            (i.collections || []).some(c => c.toLowerCase().includes(needle)) ||
            (i.playlists || []).some(p => p.toLowerCase().includes(needle))
        );
        contentEl.innerHTML = `
            <section class="jf-section">
                <div class="jf-section-header">
                    <h2 class="jf-section-title">Search: "${escapeHtml(query)}"</h2>
                    <span class="jf-section-sub">${matches.length} result(s)</span>
                </div>
                ${matches.length ? `<div class="jf-grid">${matches.map(i => cardHtml(i)).join('')}</div>` : '<div class="jf-empty">No matching offline items.</div>'}
            </section>
        `;
        bindCardClicks();
    }

    function render() {
        updateHeader();
        const downloaded = getDownloadedItems();
        const query = searchInput.value.trim();
        if (!searchBar.classList.contains('hidden') && query.length > 0) {
            renderSearch(query, downloaded);
            return;
        }
        const current = navStack[navStack.length - 1];
        switch (current.view) {
            case 'category':
                renderCategory(current.category, downloaded);
                break;
            case 'series':
                renderSeries(current.category, current.series, downloaded);
                break;
            case 'manage':
                renderManage();
                break;
            default:
                renderHome(downloaded);
                break;
        }
    }

    btnBack.addEventListener('click', () => popView());
    btnSearchToggle.addEventListener('click', () => {
        searchBar.classList.toggle('hidden');
        if (!searchBar.classList.contains('hidden')) {
            searchInput.focus();
        } else {
            searchInput.value = '';
            render();
        }
    });
    btnSearchClear.addEventListener('click', () => {
        searchInput.value = '';
        searchBar.classList.add('hidden');
        render();
    });
    searchInput.addEventListener('input', () => render());
    btnManage.addEventListener('click', () => pushView({ view: 'manage' }));
    btnGoOnline.addEventListener('click', () => {
        if (window.OfflineModeBridge) window.OfflineModeBridge.exitOfflineMode();
    });
    btnAudioClose.addEventListener('click', () => {
        audioElement.pause();
        audioElement.src = '';
        audioPlayer.classList.add('hidden');
    });

    loadLibrary();
})();
