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

    let library = {
        myMedia: [],
        items: [],
        continueWatching: [],
        continueReading: [],
        continueListening: [],
        pendingSyncCount: 0,
        totalBytes: 0
    };
    let sortMode = 'natural';
    let syncStatus = { pendingCount: 0, lastSyncedAtUtc: 0, lastError: '' };
    const navStack = [{ view: 'home' }];
    let activeModal = null;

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

    // Natural alphanumeric comparator matching NaturalOrderComparator.kt (Volume 1, 2, 10, 11, 20; 10.2 < 10.10)
    function compareNatural(a, b) {
        const sa = String(a || '');
        const sb = String(b || '');
        let ia = 0;
        let ib = 0;
        while (ia < sa.length && ib < sb.length) {
            const da = sa[ia] >= '0' && sa[ia] <= '9';
            const db = sb[ib] >= '0' && sb[ib] <= '9';
            if (da && db) {
                let ea = ia;
                while (ea < sa.length && sa[ea] >= '0' && sa[ea] <= '9') ea++;
                let eb = ib;
                while (eb < sb.length && sb[eb] >= '0' && sb[eb] <= '9') eb++;
                const na = sa.slice(ia, ea).replace(/^0+/, '');
                const nb = sb.slice(ib, eb).replace(/^0+/, '');
                if (na.length !== nb.length) return na.length - nb.length;
                if (na !== nb) return na < nb ? -1 : 1;
                if ((ea - ia) !== (eb - ib)) return (ea - ia) - (eb - ib);
                ia = ea;
                ib = eb;
            } else {
                const ca = sa[ia].toLowerCase();
                const cb = sb[ib].toLowerCase();
                if (ca !== cb) return ca < cb ? -1 : 1;
                ia++;
                ib++;
            }
        }
        return sa.length - sb.length;
    }

    function sortItems(items) {
        const copy = [...items];
        if (sortMode === 'recent') {
            return copy.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
        }
        if (sortMode === 'title') {
            return copy.sort((a, b) => compareNatural(a.title, b.title));
        }
        return copy.sort((a, b) => {
            if (a.seasonNumber != null && b.seasonNumber != null && a.seasonNumber !== b.seasonNumber) {
                return a.seasonNumber - b.seasonNumber;
            }
            const idxA = a.sortOrder != null ? a.sortOrder : a.episodeNumber;
            const idxB = b.sortOrder != null ? b.sortOrder : b.episodeNumber;
            if (idxA != null && idxB != null && idxA !== idxB) {
                return idxA - idxB;
            }
            return compareNatural(a.title, b.title);
        });
    }

    function getDownloadedItems() {
        return (library.items || []).filter(i => i.status === 'DOWNLOADED');
    }

    function isBookItem(item) {
        return item && (item.itemType === 'BOOK' || item.category === 'Books' || item.category === 'Manga');
    }

    function closeModal() {
        if (activeModal) {
            activeModal.remove();
            activeModal = null;
        }
    }

    function pushView(state) {
        navStack.push(state);
        render();
    }

    function popView() {
        if (activeModal) {
            closeModal();
            return true;
        }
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
            if (window.OfflineModeBridge && window.OfflineModeBridge.getSyncStatusJson) {
                syncStatus = JSON.parse(window.OfflineModeBridge.getSyncStatusJson() || '{}');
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
        const pending = syncStatus.pendingCount || library.pendingSyncCount || 0;
        if (syncStatus.lastError) {
            pendingSyncBadge.textContent = `Sync Error (${pending})`;
            pendingSyncBadge.classList.remove('hidden');
        } else if (pending > 0) {
            pendingSyncBadge.textContent = `${pending} Pending Sync`;
            pendingSyncBadge.classList.remove('hidden');
        } else {
            pendingSyncBadge.classList.add('hidden');
        }
    }

    // Exact count badge (NO 99+ cap!)
    function cardHtml(item, subtitleOverride, clickData, unreadCountOverride) {
        const cover = item.coverUrl
            ? `<img src="${escapeHtml(item.coverUrl)}" loading="lazy" alt="${escapeHtml(item.title)}" />`
            : `<span>${escapeHtml(item.itemType || 'Media')}</span>`;

        let topBadge = '';
        if (typeof unreadCountOverride === 'number' && unreadCountOverride > 0) {
            topBadge = `<span class="jf-badge">${unreadCountOverride}</span>`;
        } else if (item.isWatchedOrRead) {
            topBadge = `<span class="jf-badge done">${isBookItem(item) ? 'Read' : 'Watched'}</span>`;
        } else if (item.progressLabel) {
            topBadge = `<span class="jf-badge">${escapeHtml(item.progressLabel)}</span>`;
        }

        const favBadge = item.isFavorite ? '<span class="jf-badge fav">♥</span>' : '';
        const syncBadge = item.pendingSync ? '<span class="jf-badge sync">Sync</span>' : '';
        const meta = subtitleOverride || item.seriesName || item.albumName || item.category || '';
        const attrs = clickData || `data-open-item="${escapeHtml(item.id)}"`;
        const menuAttr = item.id
            ? `data-item-menu="${escapeHtml(item.id)}"`
            : `data-series-menu="${escapeHtml(item.title)}" data-series-menu-cat="${escapeHtml(item.category)}"`;

        return `
            <div class="jf-card" ${attrs}>
                <div class="jf-cover">${cover}${favBadge}${topBadge}${syncBadge}</div>
                <div class="jf-card-body">
                    <div class="jf-card-top-row">
                        <div class="jf-card-title">${escapeHtml(item.title)}</div>
                        <button class="jf-card-menu-btn" ${menuAttr} aria-label="Options">⋮</button>
                    </div>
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
                    items: [],
                    unreadCount: 0,
                    isFavorite: false
                });
            }
            const group = map.get(key);
            if (!group.coverUrl && item.coverUrl) group.coverUrl = item.coverUrl;
            if (!item.isWatchedOrRead) group.unreadCount += 1;
            if (item.isFavorite) group.isFavorite = true;
            group.items.push(item);
        }
        return Array.from(map.values()).sort((a, b) => compareNatural(a.name, b.name));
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

    function openItemMenu(itemId) {
        const item = (library.items || []).find(i => i.id === itemId);
        if (!item || !window.OfflineModeBridge) return;
        closeModal();

        const isBook = isBookItem(item);
        const markLabel = item.isWatchedOrRead
            ? (isBook ? 'Mark as unread' : 'Mark as unplayed')
            : (isBook ? 'Mark as read' : 'Mark as played');
        const favLabel = item.isFavorite ? 'Remove from Favorites' : 'Add to Favorites';

        const backdrop = document.createElement('div');
        backdrop.className = 'jf-modal-backdrop';
        backdrop.innerHTML = `
            <div class="jf-modal">
                <h3 class="jf-modal-title">${escapeHtml(item.title)}</h3>
                <div class="jf-modal-summary">${escapeHtml(item.summary || `${item.category} • ${formatBytes(item.sizeBytes)}`)}</div>
                <button class="jf-modal-btn" id="actOpen">${isBook ? 'Resume / Read' : 'Play / Resume'}</button>
                <button class="jf-modal-btn" id="actRestart">${isBook ? 'Read from beginning' : 'Play from beginning'}</button>
                <button class="jf-modal-btn" id="actMark">${markLabel}</button>
                <button class="jf-modal-btn" id="actFav">${favLabel}</button>
                <button class="jf-modal-btn danger" id="actDelete">Remove download from device</button>
                <button class="jf-modal-btn" id="actClose">Close</button>
            </div>
        `;
        backdrop.addEventListener('click', (e) => { if (e.target === backdrop) closeModal(); });
        backdrop.querySelector('#actOpen').onclick = () => { closeModal(); openItem(item.id); };
        backdrop.querySelector('#actRestart').onclick = () => { closeModal(); window.OfflineModeBridge.openItemFromBeginning(item.id); };
        backdrop.querySelector('#actMark').onclick = () => {
            window.OfflineModeBridge.setItemPlayed(item.id, !item.isWatchedOrRead);
            closeModal();
            setTimeout(loadLibrary, 150);
        };
        backdrop.querySelector('#actFav').onclick = () => {
            window.OfflineModeBridge.setItemFavorite(item.id, !item.isFavorite);
            closeModal();
            setTimeout(loadLibrary, 150);
        };
        backdrop.querySelector('#actDelete').onclick = () => {
            if (confirm('Remove this download from your device? (Does NOT delete from server.)')) {
                window.OfflineModeBridge.deleteDownload(item.downloadId);
                closeModal();
                setTimeout(loadLibrary, 250);
            }
        };
        backdrop.querySelector('#actClose').onclick = closeModal;
        document.body.appendChild(backdrop);
        activeModal = backdrop;
    }

    function openSeriesMenu(seriesName, category) {
        const items = getDownloadedItems().filter(i => i.category === category && (i.seriesName || i.title) === seriesName);
        if (!items.length || !window.OfflineModeBridge) return;
        closeModal();
        const isBook = items.some(isBookItem);
        const idsJson = JSON.stringify(items.map(i => i.id));

        const backdrop = document.createElement('div');
        backdrop.className = 'jf-modal-backdrop';
        backdrop.innerHTML = `
            <div class="jf-modal">
                <h3 class="jf-modal-title">${escapeHtml(seriesName)}</h3>
                <div class="jf-modal-summary">${items.length} downloaded item(s)</div>
                <button class="jf-modal-btn" id="actMarkAllDone">${isBook ? 'Mark all as read' : 'Mark all as played'}</button>
                <button class="jf-modal-btn" id="actMarkAllUnread">${isBook ? 'Mark all as unread' : 'Mark all as unplayed'}</button>
                <button class="jf-modal-btn" id="actClose">Close</button>
            </div>
        `;
        backdrop.addEventListener('click', (e) => { if (e.target === backdrop) closeModal(); });
        backdrop.querySelector('#actMarkAllDone').onclick = () => {
            window.OfflineModeBridge.setItemsPlayed(idsJson, true);
            closeModal();
            setTimeout(loadLibrary, 200);
        };
        backdrop.querySelector('#actMarkAllUnread').onclick = () => {
            window.OfflineModeBridge.setItemsPlayed(idsJson, false);
            closeModal();
            setTimeout(loadLibrary, 200);
        };
        backdrop.querySelector('#actClose').onclick = closeModal;
        document.body.appendChild(backdrop);
        activeModal = backdrop;
    }

    function bindCardClicks() {
        contentEl.querySelectorAll('[data-item-menu]').forEach(el => {
            el.addEventListener('click', (e) => {
                e.stopPropagation();
                openItemMenu(el.getAttribute('data-item-menu'));
            });
        });
        contentEl.querySelectorAll('[data-series-menu]').forEach(el => {
            el.addEventListener('click', (e) => {
                e.stopPropagation();
                openSeriesMenu(el.getAttribute('data-series-menu'), el.getAttribute('data-series-menu-cat'));
            });
        });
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
                if (window.OfflineModeBridge && confirm('Remove this download from your device?')) {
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
                if (window.OfflineModeBridge && confirm('Remove ALL offline downloads from this device?')) {
                    window.OfflineModeBridge.clearOfflineLibrary();
                    setTimeout(loadLibrary, 400);
                }
            });
        }
        const btnSyncNow = document.getElementById('btnSyncNow');
        if (btnSyncNow) {
            btnSyncNow.addEventListener('click', () => {
                if (window.OfflineModeBridge && window.OfflineModeBridge.syncNow) {
                    btnSyncNow.textContent = 'Syncing...';
                    window.OfflineModeBridge.syncNow();
                }
            });
        }
        const selSort = document.getElementById('selOfflineSort');
        if (selSort) {
            selSort.value = sortMode;
            selSort.addEventListener('change', () => {
                sortMode = selSort.value;
                render();
            });
        }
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

        if (library.myMedia && library.myMedia.length > 0) {
            const tiles = library.myMedia.map(cat => {
                const count = downloaded.filter(i => i.category === cat).length;
                return `<div class="jf-media-tile" data-open-category="${escapeHtml(cat)}">${escapeHtml(cat)}<small>${count} item${count === 1 ? '' : 's'}</small></div>`;
            }).join('');
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">My Media</h2></div><div class="jf-media-bar">${tiles}</div></section>`;
        }

        // Folded Continue rows (Next Up already folded in by OfflineLibraryOrganizer, 1 card per series, downloaded only!)
        const cw = library.continueWatching || [];
        if (cw.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Continue Watching</h2></div><div class="jf-carousel">${cw.map(i => cardHtml(i)).join('')}</div></section>`;
        }

        const cr = library.continueReading || [];
        if (cr.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Continue Reading</h2></div><div class="jf-carousel">${cr.map(i => cardHtml(i)).join('')}</div></section>`;
        }

        const cl = library.continueListening || [];
        if (cl.length > 0) {
            html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">Continue Listening</h2></div><div class="jf-carousel">${cl.map(i => cardHtml(i)).join('')}</div></section>`;
        }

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
                    { id: '', title: g.name, coverUrl: g.coverUrl, itemType: cat, category: cat, isFavorite: g.isFavorite },
                    `${g.items.length} item${g.items.length === 1 ? '' : 's'}`,
                    `data-open-series="${escapeHtml(g.name)}" data-series-cat="${escapeHtml(cat)}"`,
                    g.unreadCount
                )).join('');
                html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(cat)}</h2><span class="jf-section-sub">${groups.length} series</span></div><div class="jf-carousel">${cards}</div></section>`;
            } else {
                html += `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(cat)}</h2></div><div class="jf-carousel">${sortItems(catItems).map(i => cardHtml(i)).join('')}</div></section>`;
            }
        }

        contentEl.innerHTML = html;
        bindCardClicks();
    }

    function renderCategory(category, downloaded) {
        const items = downloaded.filter(i => i.category === category);
        const sortHtml = `<select id="selOfflineSort" class="jf-sort-select"><option value="natural">Natural Order</option><option value="title">Title</option><option value="recent">Recently Downloaded</option></select>`;
        if (isSeriesLibrary(items)) {
            const groups = groupBySeries(items);
            const cards = groups.map(g => cardHtml(
                { id: '', title: g.name, coverUrl: g.coverUrl, itemType: category, category, isFavorite: g.isFavorite },
                `${g.items.length} item${g.items.length === 1 ? '' : 's'}`,
                `data-open-series="${escapeHtml(g.name)}" data-series-cat="${escapeHtml(category)}"`,
                g.unreadCount
            )).join('');
            contentEl.innerHTML = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(category)}</h2>${sortHtml}</div><div class="jf-grid">${cards}</div></section>`;
        } else {
            contentEl.innerHTML = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(category)}</h2>${sortHtml}</div><div class="jf-grid">${sortItems(items).map(i => cardHtml(i)).join('')}</div></section>`;
        }
        bindCardClicks();
    }

    function renderSeries(category, seriesName, downloaded) {
        const items = sortItems(downloaded.filter(i => i.category === category && (i.seriesName || i.title) === seriesName));
        const sortHtml = `<select id="selOfflineSort" class="jf-sort-select"><option value="natural">Natural Order</option><option value="title">Title</option><option value="recent">Recently Downloaded</option></select>`;

        let html = `<section class="jf-section"><div class="jf-section-header"><h2 class="jf-section-title">${escapeHtml(seriesName)}</h2>${sortHtml}</div>`;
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
        const pending = syncStatus.pendingCount || library.pendingSyncCount || 0;
        const lastSyncStr = syncStatus.lastSyncedAtUtc
            ? new Date(syncStatus.lastSyncedAtUtc).toLocaleTimeString()
            : 'Not yet';
        const errorHtml = syncStatus.lastError
            ? `<div style="color:#ff6b6b;font-size:12px;margin-top:4px;">${escapeHtml(syncStatus.lastError)}</div>`
            : '';

        const rows = all.map(item => `
            <div class="jf-manage-row">
                <div class="jf-manage-row-info">
                    <div class="jf-manage-row-title">${escapeHtml(item.title)}</div>
                    <div class="jf-manage-row-meta">${escapeHtml(item.category)} • ${escapeHtml(item.status)} • ${formatBytes(item.sizeBytes)}</div>
                </div>
                <div class="jf-manage-actions">
                    ${item.status === 'ERROR' || item.status === 'CANCELLED' ? `<button class="jf-nav-btn" data-retry-id="${item.downloadId}">Retry</button>` : ''}
                    <button class="jf-danger-btn" data-delete-id="${item.downloadId}">Remove</button>
                </div>
            </div>
        `).join('');

        contentEl.innerHTML = `
            <section class="jf-section">
                <div class="jf-manage-summary">
                    <div>
                        <div class="jf-section-title">Offline Storage & Sync</div>
                        <div class="jf-section-sub">${all.length} item(s) • ${formatBytes(library.totalBytes)} used • ${pending} pending sync • Last sync: ${escapeHtml(lastSyncStr)}</div>
                        ${errorHtml}
                    </div>
                    <div style="display:flex;gap:8px;flex-wrap:wrap;">
                        <button id="btnSyncNow" class="jf-primary-btn">Sync Now</button>
                        <button id="btnClearOffline" class="jf-danger-btn">Clear Offline Library</button>
                    </div>
                </div>
                ${rows || '<div class="jf-empty">No downloads to manage.</div>'}
            </section>
        `;
        bindCardClicks();
    }

    function renderSearch(query, downloaded) {
        const needle = query.trim().toLowerCase();
        const matches = sortItems(downloaded.filter(i =>
            (i.title || '').toLowerCase().includes(needle) ||
            (i.seriesName || '').toLowerCase().includes(needle) ||
            (i.albumName || '').toLowerCase().includes(needle) ||
            (i.category || '').toLowerCase().includes(needle) ||
            (i.summary || '').toLowerCase().includes(needle) ||
            (i.genres || []).some(g => g.toLowerCase().includes(needle)) ||
            (i.tags || []).some(t => t.toLowerCase().includes(needle)) ||
            (i.collections || []).some(c => c.toLowerCase().includes(needle)) ||
            (i.playlists || []).some(p => p.toLowerCase().includes(needle))
        ));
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
