(function (window, $) {
    "use strict";

    // Giữ Access Token ngắn hạn hoàn toàn trong biến closure RAM, không lưu ra Web Storage trình duyệt
    let inMemoryAccessToken = null;
    let pendingTokenPromise = null;

    const ALLOWED_ALERT_TYPES = {
        success: true,
        danger: true,
        warning: true,
        info: true
    };

    /**
     * Shared Backoffice UI utilities: XSS-safe HTML escaping, global CSRF setup,
     * in-memory Session-to-JWT bridge, safe alert banners, and pagination controls.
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
                    // chỉ gắn CSRF token cho request thay đổi dữ liệu cùng origin để tránh rò token sang domain ngoài
                    if (!safeMethods.test(method) && !settings.crossDomain) {
                        xhr.setRequestHeader(csrfHeader, csrfToken);
                    }
                }
            });
        },

        /**
         * Mints or returns the cached in-memory JWT via POST /admin/session-token (deduplicating concurrent calls).
         */
        ensureAccessToken: function (forceRefresh) {
            if (!forceRefresh && inMemoryAccessToken) {
                return $.Deferred().resolve(inMemoryAccessToken).promise();
            }
            // gom các request song song vào chung 1 promise (single-flight) tránh gọi trùng POST /admin/session-token
            if (pendingTokenPromise) {
                return pendingTokenPromise;
            }

            const deferred = $.Deferred();
            pendingTokenPromise = deferred.promise();

            $.ajax({
                url: "/admin/session-token",
                method: "POST",
                dataType: "json"
            }).done(function (response) {
                const token = response && response.data ? response.data.accessToken : null;
                if (token) {
                    inMemoryAccessToken = token;
                    deferred.resolve(token);
                } else {
                    inMemoryAccessToken = null;
                    window.location.assign("/admin/login");
                    deferred.reject({ status: 401, responseJSON: { message: "Session expired" } });
                }
            }).fail(function (jqXHR) {
                inMemoryAccessToken = null;
                // Phiên hết hạn có thể bị 302 sang trang HTML login (parsererror status 200) hoặc trả 401/403
                if (jqXHR && (jqXHR.status === 401 || jqXHR.status === 403 || jqXHR.status === 200)) {
                    window.location.assign("/admin/login");
                }
                deferred.reject(jqXHR);
            }).always(function () {
                pendingTokenPromise = null;
            });

            return pendingTokenPromise;
        },

        /**
         * Executes an authenticated jQuery AJAX call against /api/v1/** using the in-memory Bearer token,
         * automatically refreshing the token once on HTTP 401.
         */
        apiRequest: function (options) {
            const deferred = $.Deferred();
            const baseOptions = $.extend({}, options || {});

            function execute(token, hasRetried) {
                const mergedHeaders = $.extend({}, baseOptions.headers || {}, {
                    Authorization: "Bearer " + token
                });
                const ajaxOptions = $.extend({}, baseOptions, {
                    headers: mergedHeaders
                });

                $.ajax(ajaxOptions)
                    .done(function (data, textStatus, jqXHR) {
                        deferred.resolve(data, textStatus, jqXHR);
                    })
                    .fail(function (jqXHR, textStatus, errorThrown) {
                        // tự xin lại Access Token mới và retry đúng 1 lần khi gặp 401 để tránh vòng lặp vô hạn
                        if (jqXHR && jqXHR.status === 401 && !hasRetried) {
                            inMemoryAccessToken = null;
                            PortalAdmin.ensureAccessToken(true)
                                .done(function (refreshedToken) {
                                    execute(refreshedToken, true);
                                })
                                .fail(function (refreshErr) {
                                    deferred.reject(refreshErr, textStatus, errorThrown);
                                });
                            return;
                        }
                        deferred.reject(jqXHR, textStatus, errorThrown);
                    });
            }

            PortalAdmin.ensureAccessToken(false)
                .done(function (token) {
                    execute(token, false);
                })
                .fail(function (err) {
                    deferred.reject(err);
                });

            return deferred.promise();
        },

        /**
         * Renders an XSS-safe Bootstrap alert message using .text() instead of raw HTML injection.
         */
        showAlert: function ($container, type, message) {
            if (!$container || !$container.length) {
                return;
            }
            const safeType = ALLOWED_ALERT_TYPES[type] ? type : "info";
            const $alert = $("<div>")
                .addClass("alert alert-" + safeType + " alert-dismissible fade show py-2 small mb-0")
                .attr("role", "alert");
            $("<span>").text(message || "").appendTo($alert);
            $("<button>")
                .attr({
                    type: "button",
                    class: "btn-close",
                    "data-bs-dismiss": "alert",
                    "aria-label": "Close"
                })
                .appendTo($alert);
            $container.empty().append($alert);
        },

        /**
         * Extracts a user-safe error message from a failed jQuery XHR ApiResponse payload.
         */
        extractErrorMessage: function (jqXHR, fallbackMessage) {
            const payload = jqXHR && jqXHR.responseJSON ? jqXHR.responseJSON : null;
            if (!payload || !payload.message) {
                return fallbackMessage || "Operation failed";
            }
            let text = String(payload.message);
            if (Array.isArray(payload.data) && payload.data.length > 0) {
                const details = payload.data
                    .map(function (item) {
                        if (!item) {
                            return "";
                        }
                        return item.field ? item.field + ": " + item.message : String(item.message || "");
                    })
                    .filter(Boolean);
                if (details.length > 0) {
                    text += " - " + details.join("; ");
                }
            }
            if (payload.traceId) {
                text += " (traceId: " + payload.traceId + ")";
            }
            return text;
        },

        /**
         * Renders Bootstrap pagination links using safe DOM construction and click binding.
         */
        renderPagination: function ($container, pageData, onPageSelect) {
            if (!$container || !$container.length) {
                return;
            }
            $container.empty();
            if (!pageData || !pageData.totalPages || pageData.totalPages <= 1) {
                return;
            }

            const currentPage = Number(pageData.page) || 0;
            const totalPages = Number(pageData.totalPages);

            function appendItem(label, targetPage, disabled, active) {
                const $li = $("<li>").addClass("page-item");
                if (disabled) {
                    $li.addClass("disabled");
                }
                if (active) {
                    $li.addClass("active");
                }
                const $btn = $("<button>")
                    .attr("type", "button")
                    .addClass("page-link")
                    .text(label);
                if (!disabled && !active && typeof onPageSelect === "function") {
                    $btn.on("click", function () {
                        onPageSelect(targetPage);
                    });
                }
                $li.append($btn);
                $container.append($li);
            }

            appendItem("Previous", currentPage - 1, !pageData.hasPrevious, false);

            const startPage = Math.max(0, currentPage - 2);
            const endPage = Math.min(totalPages - 1, startPage + 4);
            for (let p = startPage; p <= endPage; p++) {
                appendItem(String(p + 1), p, false, p === currentPage);
            }

            appendItem("Next", currentPage + 1, !pageData.hasNext, false);
        }
    };

    window.PortalAdmin = PortalAdmin;

    if ($) {
        $(function () {
            PortalAdmin.initAjaxSecurity();
        });
    }
})(window, window.jQuery);
