(() => {
    "use strict";
    const form = document.querySelector("form[data-synthetic-demo]");
    if (!form || !globalThis.SimContactIntakeForm) return;
    const endpoint = new URL(form.dataset.endpoint, location.href);
    const remaining = Date.parse(form.dataset.expiresAt) - Date.now();
    if (endpoint.origin !== location.origin || endpoint.search || endpoint.hash || endpoint.username || endpoint.password
            || !/^\/(?:[A-Za-z0-9_-]+\/)*contact\/intake$/.test(endpoint.pathname)
            || !Number.isFinite(remaining) || remaining <= 0) return;
    const controls = [...form.querySelectorAll("[data-contact-field]")];
    const presets = controls.map(control => ({ control, value: control.value }));
    const refill = () => { for (const preset of presets) preset.control.value = preset.value; };
    async function post(path, payload, signal) {
        const response = await fetch(endpoint.pathname + path, { method: "POST", credentials: "same-origin", mode: "same-origin",
            redirect: "error", cache: "no-store", referrerPolicy: "same-origin", signal,
            headers: { "Content-Type": "application/json;charset=UTF-8", "X-CSRF-Token": form.dataset.csrf,
                "X-Consent-Version": form.dataset.consentVersion }, body: JSON.stringify(payload) });
        if (!response.ok) throw new Error();
        return response.json();
    }
    const controller = globalThis.SimContactIntakeForm.mount({ enabled: true, root: form,
        fields: ["name", "work_email", "company"], marketingAllowed: false,
        issue: async (candidate, operation) => (await post("/receipt", candidate, operation.signal)).receipt,
        submit: async (payload, operation) => {
            const result = await post("/submit", payload, operation.signal);
            if (result.status === "prepared") location.reload();
            return result;
        } });
    const observer = new MutationObserver(() => { if (form.getAttribute("aria-busy") !== "true") refill(); });
    observer.observe(form, { attributes: true, attributeFilter: ["aria-busy"] });
    form.querySelector("[data-intake-clear]").addEventListener("click", refill);
    const dispose = () => { observer.disconnect(); controller.dispose(); };
    const expiry = setTimeout(dispose, Math.min(remaining, 600000));
    addEventListener("pagehide", () => { clearTimeout(expiry); dispose(); }, { once: true });
})();