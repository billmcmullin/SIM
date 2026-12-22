(function () {
    'use strict';
    window.AdminPage = window.AdminPage || {};

    function init(contextPath) {
        const host = document.getElementById('chatSearchExportContent');
        const status = document.getElementById('chatSearchExportStatus');
        const retry = document.getElementById('chatSearchExportRetryBtn');
        if (!host || !status || !retry || host.dataset.initialized === 'true') return;
        const section = host.closest('section.section');
        if (!section) return;
        const endpoint = new URL(`${contextPath || ''}/dashboard/chats`, window.location.origin);
        host.dataset.initialized = 'true';
        let loaded = false;
        let generation = 0;
        let request = null;
        let exportRequest = null;
        let lastUrl = endpoint;
        const objectUrls = new Set();

        function checkedUrl(value) {
            const url = new URL(value, window.location.href);
            if (url.origin !== window.location.origin || url.pathname !== endpoint.pathname
                || url.username || url.password || url.hash) throw new Error('Invalid chat URL');
            return url;
        }

        async function load(value) {
            const sequence = ++generation;
            request?.abort();
            const controller = new AbortController();
            request = controller;
            host.setAttribute('aria-busy', 'true');
            retry.hidden = true;
            status.textContent = 'Loading chats...';
            try {
                const url = checkedUrl(value);
                lastUrl = url;
                const response = await fetch(url, {
                    credentials: 'same-origin', headers: { Accept: 'text/html' }, signal: controller.signal
                });
                if (!response.ok) throw new Error('Chat request failed');
                const parsed = new DOMParser().parseFromString(await response.text(), 'text/html');
                if (sequence !== generation) return;
                const panel = parsed.querySelector('.chat-search-panel');
                if (!panel || !panel.querySelector('form')) throw new Error('Chat content missing');
                panel.querySelectorAll('script').forEach(script => script.remove());
                Array.from(panel.children).find(child => child.tagName === 'H1')?.remove();
                panel.querySelectorAll('.chat-search-pagination button').forEach(button => button.removeAttribute('onclick'));
                host.replaceChildren(...Array.from(panel.childNodes));
                loaded = true;
                status.textContent = '';
            } catch (error) {
                if (sequence !== generation || error?.name === 'AbortError') return;
                status.textContent = 'Unable to load chats. Please retry.';
                retry.hidden = false;
            } finally {
                if (sequence === generation) {
                    request = null;
                    host.setAttribute('aria-busy', 'false');
                }
            }
        }

        async function download(value, button) {
            if (exportRequest) return;
            const controller = new AbortController();
            exportRequest = controller;
            if (button) button.disabled = true;
            status.textContent = 'Preparing CSV...';
            try {
                const url = checkedUrl(value);
                const response = await fetch(url, {
                    credentials: 'same-origin', headers: { Accept: 'text/csv' }, signal: controller.signal
                });
                if (!response.ok || !response.headers.get('Content-Type')?.includes('text/csv')) throw new Error('CSV request failed');
                const blob = await response.blob();
                const objectUrl = URL.createObjectURL(blob);
                objectUrls.add(objectUrl);
                const link = document.createElement('a');
                link.href = objectUrl;
                const start = url.searchParams.get('start') || '';
                const end = url.searchParams.get('end') || '';
                link.download = /^\d{4}-\d{2}-\d{2}$/.test(start) && /^\d{4}-\d{2}-\d{2}$/.test(end)
                    ? `chats-${start}-to-${end}.csv` : 'chats-export.csv';
                link.hidden = true;
                document.body.appendChild(link);
                link.click();
                link.remove();
                window.setTimeout(() => { URL.revokeObjectURL(objectUrl); objectUrls.delete(objectUrl); }, 1000);
                const count = response.headers.get('X-Export-Row-Count') || '';
                status.textContent = /^\d{1,12}$/.test(count) ? `CSV ready (${count} chats).` : 'CSV ready.';
            } catch (error) {
                if (error?.name !== 'AbortError') status.textContent = 'Unable to export chats. Please retry.';
            } finally {
                exportRequest = null;
                if (button?.isConnected) button.disabled = false;
            }
        }

        host.addEventListener('submit', event => {
            if (!(event.target instanceof HTMLFormElement)) return;
            event.preventDefault();
            event.stopPropagation();
            try {
                const url = checkedUrl(event.target.getAttribute('action'));
                url.search = new URLSearchParams(new FormData(event.target)).toString();
                const action = event.submitter?.value === 'csv' ? 'csv' : 'search';
                url.searchParams.set('action', action);
                url.searchParams.delete('page');
                if (action === 'csv') void download(url, event.submitter);
                else void load(url);
            } catch {
                status.textContent = 'Unable to submit chat filters.';
            }
        });
        host.addEventListener('click', event => {
            if (!(event.target instanceof Element)) return;
            const button = event.target.closest('.chat-search-pagination button[data-chat-search-url]');
            if (!button || !host.contains(button)) return;
            event.preventDefault();
            event.stopImmediatePropagation();
            void load(button.dataset.chatSearchUrl);
        }, true);
        retry.addEventListener('click', () => { void load(lastUrl); });
        function loadWhenSelected() {
            if (section.classList.contains('active') && !loaded && !request) void load(endpoint);
        }
        const observer = new MutationObserver(loadWhenSelected);
        observer.observe(section, { attributes: true, attributeFilter: ['class'] });
        loadWhenSelected();
        window.addEventListener('pagehide', () => {
            observer.disconnect();
            request?.abort();
            exportRequest?.abort();
            objectUrls.forEach(url => URL.revokeObjectURL(url));
        }, { once: true });
    }

    window.AdminPage.ChatExport = { init };
})();