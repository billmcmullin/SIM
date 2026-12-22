(() => {
    "use strict";
    const fieldNames = new Set(["name", "work_email", "company", "company_country", "company_region",
        "product_interest", "use_case", "assistance_interest"]);
    const mounted = new WeakMap();
    const inactive = Object.freeze({ dispose() {}, cancel() {} });

    function mount(options) {
        if (!options || options.enabled !== true) return inactive;
        const form = options.root;
        const timeout = options.timeoutMs === undefined ? 2000 : options.timeoutMs;
        if (!form || form.tagName !== "FORM" || mounted.has(form) || !Array.isArray(options.fields)
                || typeof options.marketingAllowed !== "boolean" || typeof options.issue !== "function"
                || typeof options.submit !== "function" || !Number.isInteger(timeout) || timeout < 100 || timeout > 5000) return inactive;
        const approved = new Set(options.fields);
        if (approved.size !== options.fields.length || !approved.has("work_email")
                || [...approved].some(name => !fieldNames.has(name))) return inactive;
        const controls = [...form.querySelectorAll("[data-contact-field]")];
        const fieldset = form.querySelector("[data-intake-controls]");
        const submitButton = form.querySelector("[data-intake-submit]");
        const clearButton = form.querySelector("[data-intake-clear]");
        const status = form.querySelector("[data-intake-status]");
        const assistance = form.elements.namedItem("assistance_opt_in");
        const followUp = form.elements.namedItem("follow_up_requested");
        const marketing = form.elements.namedItem("marketing_opt_in");
        if (!fieldset || !submitButton || !clearButton || !status || !assistance || !followUp
                || Boolean(marketing) !== options.marketingAllowed || controls.length !== approved.size
                || new Set(controls.map(control => control.name)).size !== controls.length
                || controls.some(control => !approved.has(control.name) || !Number.isInteger(Number(control.dataset.maxCharacters))
                    || Number(control.dataset.maxCharacters) < 1 || Number(control.dataset.maxCharacters) > 2048)) return inactive;
        const allowedNames = new Set([...approved, "assistance_opt_in", "follow_up_requested", "marketing_opt_in"]);
        if ([...form.querySelectorAll("[name]")].some(control => !allowedNames.has(control.name))) return inactive;
        let disposed = false;
        let pending = null;
        const issue = options.issue;
        const submit = options.submit;

        function usable(enabled) {
            fieldset.disabled = !enabled;
            submitButton.disabled = !enabled;
            clearButton.disabled = disposed;
            form.setAttribute("aria-busy", pending ? "true" : "false");
        }

        function clearFields() {
            for (const control of controls) control.value = "";
            assistance.checked = false;
            followUp.checked = false;
            if (marketing) marketing.checked = false;
        }

        function cancel() {
            if (disposed) return;
            const operation = pending;
            pending = null;
            if (operation) {
                clearTimeout(operation.timer);
                operation.controller.abort();
            }
            clearFields();
            usable(true);
            status.textContent = operation ? "Cleared. Submission outcome unconfirmed." : "Cleared.";
        }

        async function onSubmit(event) {
            event.preventDefault();
            if (disposed || pending) return;
            if (!assistance.checked) {
                status.textContent = "Assistance permission is required.";
                assistance.reportValidity();
                return;
            }
            if (!form.reportValidity()) return;
            let candidate;
            try {
                const fields = {};
                const encoder = new TextEncoder();
                const decoder = new TextDecoder("utf-8", { fatal: true });
                let bytes = 0;
                for (const control of controls) {
                    const value = control.value;
                    if (value === "" && control.name !== "work_email") continue;
                    const encoded = encoder.encode(value);
                    bytes += encoded.length;
                    if (!value.trim() || value !== value.trim() || [...value].length > Number(control.dataset.maxCharacters)
                            || /[\u0000-\u001f\u007f-\u009f]/.test(value) || decoder.decode(encoded) !== value || bytes > 16384) throw new Error();
                    fields[control.name] = value;
                }
                candidate = Object.freeze({ submission_id: crypto.randomUUID(), fields: Object.freeze(fields),
                    assistance_opt_in: true, marketing_opt_in: Boolean(marketing && marketing.checked),
                    follow_up_requested: followUp.checked });
            } catch {
                status.textContent = "Check contact details.";
                return;
            }
            const operation = { controller: new AbortController(), timer: null };
            pending = operation;
            usable(false);
            status.textContent = "Submitting...";
            const interrupted = new Promise((resolve, reject) => {
                operation.controller.signal.addEventListener("abort", () => reject(new Error()), { once: true });
            });
            operation.timer = setTimeout(() => operation.controller.abort(), timeout);
            const invoke = callback => Promise.resolve().then(() => {
                if (pending !== operation || disposed || operation.controller.signal.aborted) throw new Error();
                return callback();
            });
            try {
                const receipt = await Promise.race([invoke(() => issue(candidate, { signal: operation.controller.signal })), interrupted]);
                if (pending !== operation || disposed) return;
                if (typeof receipt !== "string" || !/^[A-Za-z0-9_-]{43}$/.test(receipt)) throw new Error();
                const payload = Object.freeze({ ...candidate, consent_receipt: receipt });
                const result = await Promise.race([invoke(() => submit(payload, { signal: operation.controller.signal })), interrupted]);
                if (pending !== operation || disposed) return;
                if (!result || result.status !== "prepared") throw new Error();
                clearFields();
                status.textContent = "Request prepared for review.";
            } catch {
                if (pending === operation && !disposed) {
                    clearFields();
                    status.textContent = "Submission outcome unconfirmed.";
                }
            } finally {
                clearTimeout(operation.timer);
                if (pending === operation) {
                    pending = null;
                    if (!disposed) usable(true);
                }
            }
        }

        function dispose() {
            if (disposed) return;
            cancel();
            disposed = true;
            form.removeEventListener("submit", onSubmit);
            clearButton.removeEventListener("click", cancel);
            usable(false);
            mounted.delete(form);
            status.textContent = "Unavailable";
        }

        form.addEventListener("submit", onSubmit);
        clearButton.addEventListener("click", cancel);
        const controller = Object.freeze({ dispose, cancel });
        mounted.set(form, controller);
        usable(true);
        status.textContent = "";
        return controller;
    }

    globalThis.SimContactIntakeForm = Object.freeze({ mount });
})();