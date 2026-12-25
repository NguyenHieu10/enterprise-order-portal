(function (window, $) {
    "use strict";

    if (!$ || !window.PortalAdmin) {
        return;
    }

    const PortalAdmin = window.PortalAdmin;

    const NEXT_FORWARD_STATUS = {
        PENDING: "CONFIRMED",
        CONFIRMED: "PAID",
        PAID: "SHIPPING",
        SHIPPING: "COMPLETED"
    };

    const CANCELLABLE_STATUSES = {
        PENDING: true,
        CONFIRMED: true,
        PAID: true
    };

    function statusBadgeClass(status) {
        if (status === "COMPLETED") {
            return "text-bg-success";
        }
        if (status === "CANCELLED") {
            return "text-bg-danger";
        }
        if (status === "PENDING") {
            return "text-bg-warning";
        }
        return "text-bg-primary";
    }

    function getModal(elementId) {
        const element = document.getElementById(elementId);
        return element && window.bootstrap ? window.bootstrap.Modal.getOrCreateInstance(element) : null;
    }

    $(function () {
        const $root = $("#ordersPageRoot");
        if (!$root.length) {
            return;
        }

        const $alert = $("#ordersAlert");
        const $tbody = $("#ordersTableBody");
        const $pageInfo = $("#ordersPageInfo");
        const $pagination = $("#ordersPagination");

        let currentPage = 0;
        let ordersById = {};

        function buildFilterParams(page) {
            const params = {
                page: page,
                size: Number($("#orderFilterSize").val() || 20)
            };
            const customerId = ($("#orderFilterCustomerId").val() || "").trim();
            const status = ($("#orderFilterStatus").val() || "").trim();

            if (customerId) {
                params.customerId = customerId;
            }
            if (status) {
                params.status = status;
            }
            return params;
        }

        function renderEmptyRow(message) {
            const $tr = $("<tr>");
            $("<td>")
                .attr("colspan", "7")
                .addClass("text-center text-muted py-4")
                .text(message)
                .appendTo($tr);
            $tbody.empty().append($tr);
        }

        function renderOrdersTable(pageData) {
            const items = pageData && Array.isArray(pageData.items) ? pageData.items : [];
            ordersById = {};

            if (items.length === 0) {
                renderEmptyRow("No orders match the current filter.");
                $pageInfo.text("Showing 0 orders");
                PortalAdmin.renderPagination($pagination, pageData, loadOrders);
                return;
            }

            const fragment = document.createDocumentFragment();
            items.forEach(function (order) {
                ordersById[order.id] = order;

                const $tr = $("<tr>");
                $("<td>").addClass("font-monospace small").text(order.orderCode || "").appendTo($tr);

                const customerLabel = (order.customerName || "") + " (#" + (order.customerId || "") + ")";
                $("<td>").text(customerLabel).appendTo($tr);
                $("<td>").addClass("text-end").text(order.totalAmount != null ? order.totalAmount : "0.00").appendTo($tr);

                const $statusTd = $("<td>");
                $("<span>")
                    .addClass("badge " + statusBadgeClass(order.status))
                    .text(order.status || "")
                    .appendTo($statusTd);
                $tr.append($statusTd);

                const itemCount = Array.isArray(order.items) ? order.items.length : 0;
                $("<td>").addClass("small").text(itemCount + " item(s)").appendTo($tr);
                $("<td>").addClass("small text-muted").text(order.createdAt || "").appendTo($tr);

                const $actionsTd = $("<td>").addClass("text-end text-nowrap");
                const $btnGroup = $("<div>").addClass("btn-group btn-group-sm");

                if (NEXT_FORWARD_STATUS[order.status]) {
                    $("<button>")
                        .attr({ type: "button", "data-id": order.id })
                        .addClass("btn btn-outline-primary js-update-status")
                        .text("Advance")
                        .appendTo($btnGroup);
                }
                if (CANCELLABLE_STATUSES[order.status]) {
                    $("<button>")
                        .attr({ type: "button", "data-id": order.id })
                        .addClass("btn btn-outline-danger js-cancel-order")
                        .text("Cancel")
                        .appendTo($btnGroup);
                }
                $("<button>")
                    .attr({ type: "button", "data-id": order.id })
                    .addClass("btn btn-outline-secondary js-view-audit")
                    .text("Audit")
                    .appendTo($btnGroup);

                $actionsTd.append($btnGroup);
                $tr.append($actionsTd);
                fragment.appendChild($tr[0]);
            });

            $tbody.empty()[0].appendChild(fragment);
            $pageInfo.text(
                "Page " + (pageData.page + 1) + " of " + Math.max(pageData.totalPages, 1)
                + " (" + pageData.totalElements + " orders)"
            );
            PortalAdmin.renderPagination($pagination, pageData, loadOrders);
        }

        function loadOrders(page) {
            currentPage = page;
            renderEmptyRow("Loading orders...");
            PortalAdmin.apiRequest({
                url: "/api/v1/orders",
                method: "GET",
                data: buildFilterParams(page)
            }).done(function (response) {
                renderOrdersTable(response ? response.data : null);
            }).fail(function (jqXHR) {
                renderEmptyRow("Failed to load orders.");
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to load orders"));
            });
        }

        function renderAuditLogs(logs) {
            const $auditBody = $("#auditLogTableBody").empty();
            if (!Array.isArray(logs) || logs.length === 0) {
                const $empty = $("<tr>");
                $("<td>")
                    .attr("colspan", "6")
                    .addClass("text-center text-muted py-3")
                    .text("No audit records found for this order.")
                    .appendTo($empty);
                $auditBody.append($empty);
                return;
            }

            const fragment = document.createDocumentFragment();
            logs.forEach(function (entry) {
                const $tr = $("<tr>");
                $("<td>").addClass("small text-nowrap").text(entry.createdAt || "").appendTo($tr);
                $("<td>").addClass("small fw-semibold").text(entry.action || "").appendTo($tr);

                const transition = (entry.previousStatus || "-") + " -> " + (entry.newStatus || "-");
                $("<td>").addClass("small").text(transition).appendTo($tr);

                const actor = (entry.actorUsername || "system")
                    + (entry.actorRole ? " (" + entry.actorRole + ")" : "");
                $("<td>").addClass("small").text(actor).appendTo($tr);
                $("<td>").addClass("font-monospace small").text(entry.traceId || "-").appendTo($tr);

                const metadataText = entry.metadata && Object.keys(entry.metadata).length > 0
                    ? JSON.stringify(entry.metadata)
                    : "-";
                $("<td>").addClass("small font-monospace").text(metadataText).appendTo($tr);
                fragment.appendChild($tr[0]);
            });
            $auditBody[0].appendChild(fragment);
        }

        $("#orderFilterForm").on("submit", function (event) {
            event.preventDefault();
            loadOrders(0);
        });

        $("#updateStatusForm").on("submit", function (event) {
            event.preventDefault();
            const orderId = ($("#statusOrderId").val() || "").trim();
            const targetStatus = $("#targetOrderStatus").val();
            const reason = ($("#statusChangeReason").val() || "").trim();
            const $submitBtn = $("#btnSubmitStatus").prop("disabled", true);

            PortalAdmin.apiRequest({
                url: "/api/v1/orders/" + encodeURIComponent(orderId) + "/status",
                method: "PATCH",
                contentType: "application/json",
                data: JSON.stringify({
                    targetStatus: targetStatus,
                    reason: reason || null
                })
            }).done(function () {
                const modal = getModal("updateStatusModal");
                if (modal) {
                    modal.hide();
                }
                PortalAdmin.showAlert($alert, "success", "Order status updated to " + targetStatus + ".");
                loadOrders(currentPage);
            }).fail(function (jqXHR) {
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to update order status"));
            }).always(function () {
                $submitBtn.prop("disabled", false);
            });
        });

        $("#cancelOrderForm").on("submit", function (event) {
            event.preventDefault();
            const orderId = ($("#cancelOrderId").val() || "").trim();
            const reason = ($("#cancelOrderReason").val() || "").trim();
            const $submitBtn = $("#btnSubmitCancel").prop("disabled", true);

            PortalAdmin.apiRequest({
                url: "/api/v1/orders/" + encodeURIComponent(orderId) + "/cancel",
                method: "POST",
                contentType: "application/json",
                data: JSON.stringify({ reason: reason || null })
            }).done(function () {
                const modal = getModal("cancelOrderModal");
                if (modal) {
                    modal.hide();
                }
                PortalAdmin.showAlert($alert, "success", "Order cancelled and stock restored atomically.");
                loadOrders(currentPage);
            }).fail(function (jqXHR) {
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to cancel order"));
            }).always(function () {
                $submitBtn.prop("disabled", false);
            });
        });

        // Dùng Event Delegation trên tbody để sự kiện click không bị mất khi bảng render lại
        $tbody.on("click", ".js-update-status", function () {
            const order = ordersById[$(this).data("id")];
            if (!order) {
                return;
            }
            const nextStatus = NEXT_FORWARD_STATUS[order.status];
            if (!nextStatus) {
                return;
            }
            $("#statusOrderId").val(order.id);
            $("#statusOrderLabel").text(order.orderCode + " (Current: " + order.status + ")");
            $("#targetOrderStatus").empty().append(
                $("<option>").attr("value", nextStatus).text(nextStatus)
            );
            $("#statusChangeReason").val("");
            const modal = getModal("updateStatusModal");
            if (modal) {
                modal.show();
            }
        });

        $tbody.on("click", ".js-cancel-order", function () {
            const order = ordersById[$(this).data("id")];
            if (!order) {
                return;
            }
            $("#cancelOrderId").val(order.id);
            $("#cancelOrderLabel").text(order.orderCode + " (Current: " + order.status + ")");
            $("#cancelOrderReason").val("");
            const modal = getModal("cancelOrderModal");
            if (modal) {
                modal.show();
            }
        });

        $tbody.on("click", ".js-view-audit", function () {
            const order = ordersById[$(this).data("id")];
            if (!order) {
                return;
            }
            $("#auditLogOrderLabel").text("Order " + order.orderCode + " (ID #" + order.id + ")");
            const $loadingRow = $("<tr>");
            $("<td>")
                .attr("colspan", "6")
                .addClass("text-center text-muted py-3")
                .text("Loading audit logs...")
                .appendTo($loadingRow);
            $("#auditLogTableBody").empty().append($loadingRow);

            const modal = getModal("auditLogModal");
            if (modal) {
                modal.show();
            }

            PortalAdmin.apiRequest({
                url: "/api/v1/orders/" + encodeURIComponent(order.id) + "/audit-logs",
                method: "GET"
            }).done(function (response) {
                renderAuditLogs(response ? response.data : []);
            }).fail(function (jqXHR) {
                const $errRow = $("<tr>");
                $("<td>")
                    .attr("colspan", "6")
                    .addClass("text-center text-danger py-3")
                    .text(PortalAdmin.extractErrorMessage(jqXHR, "Failed to load audit logs"))
                    .appendTo($errRow);
                $("#auditLogTableBody").empty().append($errRow);
            });
        });

        loadOrders(0);
    });
})(window, window.jQuery);
