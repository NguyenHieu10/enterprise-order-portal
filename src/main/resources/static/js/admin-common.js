(function (window, $) {
    "use strict";

    /**
     * Shared Backoffice UI utilities: XSS-safe HTML escaping and global CSRF header setup for jQuery AJAX.
     */
    const PortalAdmin = {
        /**
         * Escapes HTML special characters before any string interpolation (prefer jQuery .text() whenever possible).
         */
        escapeHtml: function (value) {
            if (value === null || value === undefined) {
                return "";
            }
            return String(value)
                .replace(/&/g, "&amp;")
                .replace(/</g, "&lt;")
                .replace(/>/g, "&gt;")
                .replace(/"/g, "&quot;")
                .replace(/'/g, "&#39;");
        },

        /**
         * Configures $.ajaxSetup to attach Spring Security CSRF header read from <meta> tags on mutating requests.
         */
        initAjaxSecurity: function () {
            if (!$) {
                return;
            }
            const csrfToken = $('meta[name="_csrf"]').attr("content");
            const csrfHeader = $('meta[name="_csrf_header"]').attr("content");
            if (!csrfToken || !csrfHeader) {
                return;
            }
            const safeMethods = /^(GET|HEAD|OPTIONS|TRACE)$/i;
            $.ajaxSetup({
                beforeSend: function (xhr, settings) {
                    const method = (settings.type || settings.method || "GET").toUpperCase();
                    if (!safeMethods.test(method) && !settings.crossDomain) {
                        xhr.setRequestHeader(csrfHeader, csrfToken);
                    }
                }
            });
        }
    };

    window.PortalAdmin = PortalAdmin;

    if ($) {
        $(function () {
            PortalAdmin.initAjaxSecurity();
        });
    }
})(window, window.jQuery);
