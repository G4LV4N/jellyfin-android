(function () {
    'use strict';

    const bridge = window.OfflineReaderBridge || null;
    const PREFS_KEY = 'myjellyfin_offline_reader_prefs_v1';

    const els = {
        topBar: document.getElementById('topBar'),
        bottomBar: document.getElementById('bottomBar'),
        settingsPanel: document.getElementById('settingsPanel'),
        comicSettings: document.getElementById('comicSettings'),
        epubSettings: document.getElementById('epubSettings'),
        status: document.getElementById('statusMessage'),
        comicStage: document.getElementById('comicStage'),
        pdfStage: document.getElementById('pdfStage'),
        epubStage: document.getElementById('epubStage'),
        bookTitle: document.getElementById('bookTitle'),
        bookSubtitle: document.getElementById('bookSubtitle'),
        pageSlider: document.getElementById('pageSlider'),
        pageCounter: document.getElementById('pageCounter'),
        btnBack: document.getElementById('btnBack'),
        btnSettings: document.getElementById('btnSettings'),
        btnCloseSettings: document.getElementById('btnCloseSettings'),
        btnPrev: document.getElementById('btnPrev'),
        btnNext: document.getElementById('btnNext'),
        selDirection: document.getElementById('selDirection'),
        selLayout: document.getElementById('selLayout'),
        chkCoverOffset: document.getElementById('chkCoverOffset'),
        selFit: document.getElementById('selFit'),
        selEpubFlow: document.getElementById('selEpubFlow'),
        selEpubColumns: document.getElementById('selEpubColumns'),
        selEpubTheme: document.getElementById('selEpubTheme'),
        rngFontSize: document.getElementById('rngFontSize'),
        rngLineHeight: document.getElementById('rngLineHeight'),
        rngMargin: document.getElementById('rngMargin')
    };

    const state = {
        mode: 'comic',
        itemId: '',
        title: 'Offline Book',
        seriesName: '',
        pageIndex: 0,
        pageCount: 1,
        epubCfi: '',
        manifest: null,
        pdfDoc: null,
        epubBook: null,
        epubRendition: null,
        toolbarsVisible: false,
        prefs: loadPrefs(),
        touchStartX: null,
        touchStartY: null
    };

    function loadPrefs() {
        const defaults = {
            direction: 'ltr',
            layout: 'single',
            coverOffset: true,
            fit: 'screen',
            epubFlow: 'paginated',
            epubColumns: 'single',
            epubTheme: 'dark',
            fontSize: 110,
            lineHeight: 1.5,
            margin: 24
        };
        try {
            const localPrefs = JSON.parse(localStorage.getItem(PREFS_KEY) || '{}');
            const syncedPrefs = (bridge && bridge.getSyncedReaderPrefs)
                ? JSON.parse(bridge.getSyncedReaderPrefs() || '{}')
                : {};
            return Object.assign(defaults, localPrefs, syncedPrefs);
        } catch (_) {
            return defaults;
        }
    }

    function savePrefs() {
        const serialized = JSON.stringify(state.prefs);
        try {
            localStorage.setItem(PREFS_KEY, serialized);
        } catch (_) {}
        try {
            if (bridge && bridge.saveSyncedReaderPrefs) {
                bridge.saveSyncedReaderPrefs(serialized);
            }
        } catch (_) {}
    }

    function setToolbarsVisible(visible) {
        state.toolbarsVisible = visible;
        els.topBar.classList.toggle('hidden', !visible);
        els.bottomBar.classList.toggle('hidden', !visible);
        if (!visible) {
            els.settingsPanel.classList.add('hidden');
        }
    }

    function toggleToolbars() {
        setToolbarsVisible(!state.toolbarsVisible);
    }

    function updateCounter() {
        const current = Math.min(Math.max(state.pageIndex + 1, 1), Math.max(state.pageCount, 1));
        els.pageSlider.max = String(Math.max(state.pageCount, 1));
        els.pageSlider.value = String(current);
        els.pageCounter.textContent = `${current} / ${Math.max(state.pageCount, 1)}`;
    }

    function reportProgress(explicitCompleted) {
        if (!bridge || !bridge.saveProgress) return;
        try {
            bridge.saveProgress(
                state.pageIndex,
                state.pageCount,
                state.epubCfi || '',
                Boolean(explicitCompleted)
            );
        } catch (_) {}
    }

    window.__offlineReaderFlushProgress = function () {
        reportProgress(false);
    };

    function applyComicClasses(stage) {
        stage.classList.remove('fit-screen', 'fit-width', 'fit-height', 'fit-original', 'spread', 'webtoon');
        if (state.prefs.direction === 'webtoon') {
            stage.classList.add('webtoon');
            return;
        }
        stage.classList.add(`fit-${state.prefs.fit}`);
        if (state.prefs.layout === 'double') {
            stage.classList.add('spread');
        }
    }

    function getSpreadIndices(index) {
        if (state.prefs.layout !== 'double' || state.prefs.direction === 'webtoon') {
            return [index];
        }
        if (state.prefs.coverOffset && index === 0) {
            return [0];
        }
        const pairStart = state.prefs.coverOffset
            ? (index % 2 === 1 ? index : index - 1)
            : (index % 2 === 0 ? index : index - 1);
        const indices = [pairStart];
        if (pairStart + 1 < state.pageCount) {
            indices.push(pairStart + 1);
        }
        return state.prefs.direction === 'rtl' ? indices.reverse() : indices;
    }

    function renderComic() {
        if (!state.manifest) return;
        applyComicClasses(els.comicStage);
        els.comicStage.innerHTML = '';

        if (state.prefs.direction === 'webtoon') {
            state.manifest.pages.forEach((p, idx) => {
                const img = document.createElement('img');
                img.className = 'comic-page';
                img.loading = idx <= state.pageIndex + 3 ? 'eager' : 'lazy';
                img.src = `/offline/${state.itemId}/pages/${p.localFile}`;
                img.alt = `Page ${idx + 1}`;
                els.comicStage.appendChild(img);
            });
            const target = els.comicStage.children[state.pageIndex];
            if (target) target.scrollIntoView({ behavior: 'auto' });
        } else {
            const indices = getSpreadIndices(state.pageIndex);
            indices.forEach((idx) => {
                const p = state.manifest.pages[idx];
                if (!p) return;
                const img = document.createElement('img');
                img.className = 'comic-page';
                img.src = `/offline/${state.itemId}/pages/${p.localFile}`;
                img.alt = `Page ${idx + 1}`;
                els.comicStage.appendChild(img);
            });
            // Preload adjacent pages
            [state.pageIndex + 1, state.pageIndex + 2, state.pageIndex - 1].forEach((idx) => {
                if (idx >= 0 && idx < state.manifest.pages.length) {
                    const pre = new Image();
                    pre.src = `/offline/${state.itemId}/pages/${state.manifest.pages[idx].localFile}`;
                }
            });
        }

        updateCounter();
        reportProgress(state.pageIndex >= state.pageCount - 1);
    }

    async function renderPdf() {
        if (!state.pdfDoc) return;
        applyComicClasses(els.pdfStage);
        els.pdfStage.innerHTML = '';

        const indices = getSpreadIndices(state.pageIndex);
        for (const idx of indices) {
            const page = await state.pdfDoc.getPage(idx + 1);
            const scale = state.prefs.fit === 'original' ? 1.5 : 1.75;
            const viewport = page.getViewport({ scale });
            const canvas = document.createElement('canvas');
            canvas.className = 'pdf-canvas';
            canvas.width = Math.floor(viewport.width);
            canvas.height = Math.floor(viewport.height);
            const ctx = canvas.getContext('2d');
            await page.render({ canvasContext: ctx, viewport }).promise;
            els.pdfStage.appendChild(canvas);
        }

        updateCounter();
        reportProgress(state.pageIndex >= state.pageCount - 1);
    }

    function applyEpubThemeAndStyles() {
        document.body.classList.remove('theme-dark', 'theme-sepia', 'theme-light');
        document.body.classList.add(`theme-${state.prefs.epubTheme}`);
        if (!state.epubRendition) return;

        const palettes = {
            dark: { bg: '#101010', fg: '#f0f0f0' },
            sepia: { bg: '#f4ecd8', fg: '#3b2f20' },
            light: { bg: '#fafafa', fg: '#181818' }
        };
        const p = palettes[state.prefs.epubTheme] || palettes.dark;

        state.epubRendition.themes.default({
            body: {
                background: `${p.bg} !important`,
                color: `${p.fg} !important`,
                'font-size': `${state.prefs.fontSize}% !important`,
                'line-height': `${state.prefs.lineHeight} !important`,
                padding: `0 ${state.prefs.margin}px !important`
            }
        });
    }

    async function initEpub(url) {
        if (!window.ePub) {
            throw new Error('epub.js is not available in the offline reader bundle.');
        }
        state.epubBook = window.ePub(url);
        const spread = state.prefs.epubColumns === 'two' ? 'always' : 'none';
        state.epubRendition = state.epubBook.renderTo(els.epubStage, {
            width: '100%',
            height: '100%',
            flow: state.prefs.epubFlow,
            spread
        });

        applyEpubThemeAndStyles();

        state.epubRendition.on('relocated', (location) => {
            state.epubCfi = location?.start?.cfi || '';
            const pct = location?.start?.percentage;
            if (typeof pct === 'number') {
                state.pageCount = 100;
                state.pageIndex = Math.round(pct * 99);
            }
            updateCounter();
            reportProgress(location?.atEnd);
        });

        state.epubRendition.on('click', (event) => {
            handleViewportTap(event.clientX, event.clientY);
        });

        if (state.epubCfi) {
            await state.epubRendition.display(state.epubCfi);
        } else {
            await state.epubRendition.display();
        }
        await state.epubBook.locations.generate(1024).catch(() => {});
        els.epubSettings.classList.remove('hidden');
        els.epubStage.classList.remove('hidden');
        els.status.classList.add('hidden');
    }

    async function initPdf(url) {
        if (!window.pdfjsLib) {
            throw new Error('pdf.js is not available in the offline reader bundle.');
        }
        window.pdfjsLib.GlobalWorkerOptions.workerSrc = 'vendor/pdf.worker.min.js';
        state.pdfDoc = await window.pdfjsLib.getDocument({ url }).promise;
        state.pageCount = state.pdfDoc.numPages;
        state.pageIndex = Math.min(Math.max(state.pageIndex, 0), state.pageCount - 1);
        els.comicSettings.classList.remove('hidden');
        els.pdfStage.classList.remove('hidden');
        els.status.classList.add('hidden');
        await renderPdf();
    }

    async function initComic(manifestUrl) {
        const res = await fetch(manifestUrl);
        if (!res.ok) throw new Error(`Unable to load pages.json (HTTP ${res.status})`);
        state.manifest = await res.json();
        state.pageCount = state.manifest.pageCount || state.manifest.pages.length;
        state.pageIndex = Math.min(Math.max(state.pageIndex, 0), state.pageCount - 1);

        // Auto-select RTL for manga
        if (state.manifest.isManga || String(state.manifest.readingDirection).toLowerCase().includes('right')) {
            state.prefs.direction = 'rtl';
            els.selDirection.value = 'rtl';
        }

        els.comicSettings.classList.remove('hidden');
        els.comicStage.classList.remove('hidden');
        els.status.classList.add('hidden');
        renderComic();
    }

    function stepPage(delta) {
        if (state.mode === 'epub' && state.epubRendition) {
            if (delta > 0) state.epubRendition.next();
            else state.epubRendition.prev();
            return;
        }
        const jump = (state.prefs.layout === 'double' && state.prefs.direction !== 'webtoon') ? 2 : 1;
        const nextIdx = Math.min(Math.max(state.pageIndex + delta * jump, 0), state.pageCount - 1);
        if (nextIdx === state.pageIndex) return;
        state.pageIndex = nextIdx;
        if (state.mode === 'comic') renderComic();
        else if (state.mode === 'pdf') void renderPdf();
    }

    function handleViewportTap(clientX, clientY) {
        const w = window.innerWidth;
        const h = window.innerHeight;
        // Top or bottom 16% toggles toolbars (matches Step 5 BookOsd behavior)
        if (clientY <= h * 0.16 || clientY >= h * 0.84) {
            toggleToolbars();
            return;
        }
        // If toolbars are visible and user taps main area, dismiss them first
        if (state.toolbarsVisible) {
            setToolbarsVisible(false);
            return;
        }
        if (state.prefs.direction === 'webtoon') {
            toggleToolbars();
            return;
        }
        const isLeft = clientX < w * 0.35;
        const isRight = clientX > w * 0.65;
        if (!isLeft && !isRight) {
            toggleToolbars();
            return;
        }
        const dir = state.prefs.direction === 'rtl' ? -1 : 1;
        stepPage(isRight ? dir : -dir);
    }

    function bindEvents() {
        els.btnBack.addEventListener('click', () => bridge && bridge.closeReader && bridge.closeReader());
        els.btnSettings.addEventListener('click', () => els.settingsPanel.classList.toggle('hidden'));
        els.btnCloseSettings.addEventListener('click', () => els.settingsPanel.classList.add('hidden'));
        els.btnPrev.addEventListener('click', () => stepPage(state.prefs.direction === 'rtl' ? 1 : -1));
        els.btnNext.addEventListener('click', () => stepPage(state.prefs.direction === 'rtl' ? -1 : 1));

        els.pageSlider.addEventListener('input', () => {
            const idx = Math.max(parseInt(els.pageSlider.value, 10) - 1, 0);
            state.pageIndex = idx;
            if (state.mode === 'comic') renderComic();
            else if (state.mode === 'pdf') void renderPdf();
            else if (state.mode === 'epub' && state.epubBook?.locations) {
                const cfi = state.epubBook.locations.cfiFromPercentage(idx / Math.max(state.pageCount, 1));
                if (cfi) void state.epubRendition.display(cfi);
            }
        });

        // Sync form controls
        els.selDirection.value = state.prefs.direction;
        els.selLayout.value = state.prefs.layout;
        els.chkCoverOffset.checked = state.prefs.coverOffset;
        els.selFit.value = state.prefs.fit;
        els.selEpubFlow.value = state.prefs.epubFlow;
        els.selEpubColumns.value = state.prefs.epubColumns;
        els.selEpubTheme.value = state.prefs.epubTheme;
        els.rngFontSize.value = String(state.prefs.fontSize);
        els.rngLineHeight.value = String(state.prefs.lineHeight);
        els.rngMargin.value = String(state.prefs.margin);

        const rerenderComicOrPdf = () => {
            savePrefs();
            if (state.mode === 'comic') renderComic();
            else if (state.mode === 'pdf') void renderPdf();
        };

        els.selDirection.addEventListener('change', () => { state.prefs.direction = els.selDirection.value; rerenderComicOrPdf(); });
        els.selLayout.addEventListener('change', () => { state.prefs.layout = els.selLayout.value; rerenderComicOrPdf(); });
        els.chkCoverOffset.addEventListener('change', () => { state.prefs.coverOffset = els.chkCoverOffset.checked; rerenderComicOrPdf(); });
        els.selFit.addEventListener('change', () => { state.prefs.fit = els.selFit.value; rerenderComicOrPdf(); });

        const rerenderEpub = () => {
            savePrefs();
            applyEpubThemeAndStyles();
        };
        els.selEpubTheme.addEventListener('change', () => { state.prefs.epubTheme = els.selEpubTheme.value; rerenderEpub(); });
        els.rngFontSize.addEventListener('input', () => { state.prefs.fontSize = parseInt(els.rngFontSize.value, 10); rerenderEpub(); });
        els.rngLineHeight.addEventListener('input', () => { state.prefs.lineHeight = parseFloat(els.rngLineHeight.value); rerenderEpub(); });
        els.rngMargin.addEventListener('input', () => { state.prefs.margin = parseInt(els.rngMargin.value, 10); rerenderEpub(); });
        els.selEpubFlow.addEventListener('change', () => {
            state.prefs.epubFlow = els.selEpubFlow.value;
            savePrefs();
            if (state.epubRendition) state.epubRendition.flow(state.prefs.epubFlow);
        });
        els.selEpubColumns.addEventListener('change', () => {
            state.prefs.epubColumns = els.selEpubColumns.value;
            savePrefs();
            if (state.epubRendition) state.epubRendition.spread(state.prefs.epubColumns === 'two' ? 'always' : 'none');
        });

        // Tap & swipe navigation
        const viewport = document.getElementById('viewport');
        viewport.addEventListener('click', (e) => {
            if (e.target.closest('.toolbar') || e.target.closest('.settings-panel')) return;
            handleViewportTap(e.clientX, e.clientY);
        });
        viewport.addEventListener('touchstart', (e) => {
            if (e.touches.length === 1) {
                state.touchStartX = e.touches[0].clientX;
                state.touchStartY = e.touches[0].clientY;
            }
        }, { passive: true });
        viewport.addEventListener('touchend', (e) => {
            if (state.touchStartX == null || state.prefs.direction === 'webtoon') return;
            const dx = e.changedTouches[0].clientX - state.touchStartX;
            const dy = e.changedTouches[0].clientY - state.touchStartY;
            state.touchStartX = null;
            state.touchStartY = null;
            if (Math.abs(dx) > 50 && Math.abs(dx) > Math.abs(dy)) {
                const dir = state.prefs.direction === 'rtl' ? -1 : 1;
                stepPage(dx < 0 ? dir : -dir);
            }
        }, { passive: true });

        document.addEventListener('keydown', (e) => {
            if (e.key === 'ArrowRight') stepPage(state.prefs.direction === 'rtl' ? -1 : 1);
            else if (e.key === 'ArrowLeft') stepPage(state.prefs.direction === 'rtl' ? 1 : -1);
            else if (e.key === 'Escape' && state.toolbarsVisible) setToolbarsVisible(false);
        });
    }

    async function boot() {
        bindEvents();
        try {
            const raw = bridge && bridge.getReaderConfig ? bridge.getReaderConfig() : null;
            if (!raw) throw new Error('Reader configuration missing.');
            const cfg = JSON.parse(raw);
            state.mode = cfg.mode;
            state.itemId = cfg.itemId;
            state.title = cfg.title || 'Offline Book';
            state.seriesName = cfg.seriesName || '';
            state.pageIndex = cfg.pageIndex || 0;
            state.epubCfi = cfg.epubCfi || '';

            els.bookTitle.textContent = state.title;
            els.bookSubtitle.textContent = state.seriesName || state.mode.toUpperCase();

            if (state.mode === 'comic') {
                await initComic(cfg.sourceUrl);
            } else if (state.mode === 'pdf') {
                await initPdf(cfg.sourceUrl);
            } else if (state.mode === 'epub') {
                await initEpub(cfg.sourceUrl);
            } else {
                throw new Error(`Unsupported offline book format: ${state.mode}`);
            }
        } catch (err) {
            els.status.textContent = `Could not open item offline: ${err.message || err}`;
            setToolbarsVisible(true);
        }
    }

    boot();
})();
