(function (window, $) {
    "use strict";

    if (!$ || !window.PortalAdmin) {
        return;
    }

    const PortalAdmin = window.PortalAdmin;
    const DEFAULT_PAGE_SIZE = 10;

    function statusBadgeClass(status) {
        if (status === "ACTIVE") {
            return "text-bg-success";
        }
        if (status === "OUT_OF_STOCK") {
            return "text-bg-warning";
        }
        return "text-bg-secondary";
    }

    function getModal(elementId) {
        const element = document.getElementById(elementId);
        return element && window.bootstrap ? window.bootstrap.Modal.getOrCreateInstance(element) : null;
    }

    $(function () {
        const $root = $("#productsPageRoot");
        if (!$root.length) {
            return;
        }

        const isAdmin = String($root.data("is-admin")) === "true";
        const $alert = $("#productsAlert");
        const $tbody = $("#productsTableBody");
        const $pageInfo = $("#productsPageInfo");
        const $pagination = $("#productsPagination");

        let currentPage = 0;
        let productsById = {};

        function buildFilterParams(page) {
            const params = {
                page: page,
                size: DEFAULT_PAGE_SIZE,
                sortBy: $("#filterSortBy").val() || "createdAt",
                sortDir: "desc"
            };
            const keyword = ($("#filterKeyword").val() || "").trim();
            const category = ($("#filterCategory").val() || "").trim();
            const status = ($("#filterStatus").val() || "").trim();
            const minPrice = ($("#filterMinPrice").val() || "").trim();
            const maxPrice = ($("#filterMaxPrice").val() || "").trim();

            if (keyword) {
                params.keyword = keyword;
            }
            if (category) {
                params.category = category;
            }
            if (status) {
                params.status = status;
            }
            if (minPrice) {
                params.minPrice = minPrice;
            }
            if (maxPrice) {
                params.maxPrice = maxPrice;
            }
            return params;
        }

        function renderEmptyRow(message) {
            const $tr = $("<tr>");
            $("<td>")
                .attr("colspan", "8")
                .addClass("text-center text-muted py-4")
                .text(message)
                .appendTo($tr);
            $tbody.empty().append($tr);
        }

        function renderProductsTable(pageData) {
            const items = pageData && Array.isArray(pageData.items) ? pageData.items : [];
            productsById = {};

            if (items.length === 0) {
                renderEmptyRow("No products match the current filter.");
                $pageInfo.text("Showing 0 products");
                PortalAdmin.renderPagination($pagination, pageData, loadProducts);
                return;
            }

            const fragment = document.createDocumentFragment();
            items.forEach(function (product) {
                productsById[product.id] = product;

                const $tr = $("<tr>");
                $("<td>").addClass("small text-muted").text(product.id).appendTo($tr);
                $("<td>").addClass("font-monospace small").text(product.sku || "").appendTo($tr);
                $("<td>").text(product.name || "").appendTo($tr);
                $("<td>").text(product.category || "").appendTo($tr);
                $("<td>").addClass("text-end").text(product.price != null ? product.price : "0.00").appendTo($tr);
                $("<td>").addClass("text-end").text(product.stock != null ? product.stock : 0).appendTo($tr);

                const $statusTd = $("<td>");
                $("<span>")
                    .addClass("badge " + statusBadgeClass(product.status))
                    .text(product.status || "")
                    .appendTo($statusTd);
                $tr.append($statusTd);

                const $actionsTd = $("<td>").addClass("text-end text-nowrap");
                const $btnGroup = $("<div>").addClass("btn-group btn-group-sm");

                $("<button>")
                    .attr({ type: "button", "data-id": product.id })
                    .addClass("btn btn-outline-primary js-edit-product")
                    .text("Edit")
                    .appendTo($btnGroup);
                $("<button>")
                    .attr({ type: "button", "data-id": product.id })
                    .addClass("btn btn-outline-secondary js-adjust-stock")
                    .text("Stock")
                    .appendTo($btnGroup);
                $("<button>")
                    .attr({ type: "button", "data-id": product.id })
                    .addClass("btn btn-outline-info js-view-specs")
                    .text("Specs")
                    .appendTo($btnGroup);

                if (isAdmin && product.status !== "DISCONTINUED") {
                    $("<button>")
                        .attr({ type: "button", "data-id": product.id })
                        .addClass("btn btn-outline-danger js-discontinue-product")
                        .text("Discontinue")
                        .appendTo($btnGroup);
                }

                $actionsTd.append($btnGroup);
                $tr.append($actionsTd);
                fragment.appendChild($tr[0]);
            });

            $tbody.empty()[0].appendChild(fragment);
            $pageInfo.text(
                "Page " + (pageData.page + 1) + " of " + Math.max(pageData.totalPages, 1)
                + " (" + pageData.totalElements + " products)"
            );
            PortalAdmin.renderPagination($pagination, pageData, loadProducts);
        }

        function loadProducts(page) {
            currentPage = page;
            renderEmptyRow("Loading products...");
            PortalAdmin.apiRequest({
                url: "/api/v1/products",
                method: "GET",
                data: buildFilterParams(page)
            }).done(function (response) {
                renderProductsTable(response ? response.data : null);
            }).fail(function (jqXHR) {
                renderEmptyRow("Failed to load products.");
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to load products"));
            });
        }

        function renderSpecModalContent(spec) {
            const $body = $("#productSpecModalBody").empty();
            const $meta = $("<p>").addClass("small text-muted mb-3");
            $meta.text("SKU: " + (spec.sku || "") + " | Category: " + (spec.category || ""));
            $body.append($meta);

            if (Array.isArray(spec.tags) && spec.tags.length > 0) {
                const $tagsDiv = $("<div>").addClass("mb-3 d-flex flex-wrap gap-1");
                spec.tags.forEach(function (tag) {
                    $("<span>").addClass("badge text-bg-light border").text(tag).appendTo($tagsDiv);
                });
                $body.append($tagsDiv);
            }

            const attrs = spec.attributes || {};
            const keys = Object.keys(attrs);
            if (keys.length === 0) {
                $("<p>").addClass("small text-muted mb-0").text("No attributes recorded.").appendTo($body);
                return;
            }

            const $table = $("<table>").addClass("table table-sm table-bordered mb-0");
            const $specBody = $("<tbody>");
            keys.forEach(function (key) {
                const rawVal = attrs[key];
                const formattedVal = rawVal !== null && typeof rawVal === "object"
                    ? JSON.stringify(rawVal)
                    : String(rawVal == null ? "" : rawVal);
                const $row = $("<tr>");
                $("<th>").addClass("small bg-light w-35").text(key).appendTo($row);
                $("<td>").addClass("small font-monospace").text(formattedVal).appendTo($row);
                $specBody.append($row);
            });
            $table.append($specBody);
            $body.append($table);
        }

        $("#btnOpenCreateProduct").on("click", function () {
            $("#productModalTitle").text("New Product");
            $("#productFormId").val("");
            $("#productFormSku").val("").prop("disabled", false);
            $("#productFormName").val("");
            $("#productFormCategory").val("");
            $("#productFormPrice").val("");
            $("#productFormStock").val("0");
            $("#productFormStockGroup").removeClass("d-none");
            $("#productFormStatusGroup").addClass("d-none");
            const modal = getModal("productFormModal");
            if (modal) {
                modal.show();
            }
        });

        $("#productFilterForm").on("submit", function (event) {
            event.preventDefault();
            loadProducts(0);
        });

        $("#productSaveForm").on("submit", function (event) {
            event.preventDefault();
            const productId = ($("#productFormId").val() || "").trim();
            const isEdit = productId.length > 0;
            const $submitBtn = $("#btnSaveProduct").prop("disabled", true);

            // Gửi chuỗi số thập phân sang Jackson BigDecimal để tránh sai số IEEE-754 và tránh ép rỗng thành 0
            const rawPrice = ($("#productFormPrice").val() || "").trim();
            const priceValue = rawPrice ? rawPrice : null;

            const payload = isEdit
                ? {
                    name: ($("#productFormName").val() || "").trim(),
                    category: ($("#productFormCategory").val() || "").trim(),
                    price: priceValue,
                    status: $("#productFormStatus").val()
                }
                : {
                    sku: ($("#productFormSku").val() || "").trim(),
                    name: ($("#productFormName").val() || "").trim(),
                    category: ($("#productFormCategory").val() || "").trim(),
                    price: priceValue,
                    stock: Number($("#productFormStock").val() || 0)
                };

            PortalAdmin.apiRequest({
                url: isEdit ? "/api/v1/products/" + encodeURIComponent(productId) : "/api/v1/products",
                method: isEdit ? "PUT" : "POST",
                contentType: "application/json",
                data: JSON.stringify(payload)
            }).done(function () {
                const modal = getModal("productFormModal");
                if (modal) {
                    modal.hide();
                }
                PortalAdmin.showAlert(
                    $alert,
                    "success",
                    isEdit ? "Product updated successfully." : "Product created successfully."
                );
                loadProducts(isEdit ? currentPage : 0);
            }).fail(function (jqXHR) {
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to save product"));
            }).always(function () {
                $submitBtn.prop("disabled", false);
            });
        });

        $("#adjustStockForm").on("submit", function (event) {
            event.preventDefault();
            const productId = ($("#adjustStockProductId").val() || "").trim();
            const delta = Number($("#adjustStockDelta").val());
            const $submitBtn = $("#btnSubmitStock").prop("disabled", true);

            PortalAdmin.apiRequest({
                url: "/api/v1/products/" + encodeURIComponent(productId) + "/stock",
                method: "PATCH",
                contentType: "application/json",
                data: JSON.stringify({ delta: delta })
            }).done(function () {
                const modal = getModal("adjustStockModal");
                if (modal) {
                    modal.hide();
                }
                PortalAdmin.showAlert($alert, "success", "Product stock adjusted successfully.");
                loadProducts(currentPage);
            }).fail(function (jqXHR) {
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to adjust stock"));
            }).always(function () {
                $submitBtn.prop("disabled", false);
            });
        });

        // Dùng Event Delegation trên tbody để các nút vẫn hoạt động sau mỗi lần lọc hoặc chuyển trang
        $tbody.on("click", ".js-edit-product", function () {
            const product = productsById[$(this).data("id")];
            if (!product) {
                return;
            }
            $("#productModalTitle").text("Edit Product #" + product.id);
            $("#productFormId").val(product.id);
            $("#productFormSku").val(product.sku || "").prop("disabled", true);
            $("#productFormName").val(product.name || "");
            $("#productFormCategory").val(product.category || "");
            $("#productFormPrice").val(product.price != null ? product.price : "");
            const $statusSelect = $("#productFormStatus");
            $statusSelect.val(product.status || "ACTIVE");
            // Khóa chuyển vào/ra khỏi DISCONTINUED trên UI cho STAFF để đồng bộ với quyền ADMIN trên backend
            $statusSelect.prop("disabled", !isAdmin && product.status === "DISCONTINUED");
            $statusSelect.find("option[value='DISCONTINUED']").prop("disabled", !isAdmin);
            $("#productFormStockGroup").addClass("d-none");
            $("#productFormStatusGroup").removeClass("d-none");
            const modal = getModal("productFormModal");
            if (modal) {
                modal.show();
            }
        });

        $tbody.on("click", ".js-adjust-stock", function () {
            const product = productsById[$(this).data("id")];
            if (!product) {
                return;
            }
            $("#adjustStockProductId").val(product.id);
            $("#adjustStockProductLabel").text(product.sku + " - " + product.name + " (Current stock: " + product.stock + ")");
            $("#adjustStockDelta").val("");
            const modal = getModal("adjustStockModal");
            if (modal) {
                modal.show();
            }
        });

        $tbody.on("click", ".js-view-specs", function () {
            const productId = $(this).data("id");
            const $body = $("#productSpecModalBody").empty();
            $("<p>").addClass("text-muted small mb-0").text("Loading specifications...").appendTo($body);
            const modal = getModal("productSpecModal");
            if (modal) {
                modal.show();
            }

            PortalAdmin.apiRequest({
                url: "/api/v1/products/" + encodeURIComponent(productId) + "/specs",
                method: "GET"
            }).done(function (response) {
                if (response && response.data) {
                    renderSpecModalContent(response.data);
                }
            }).fail(function (jqXHR) {
                const msg = jqXHR && jqXHR.status === 404
                    ? "No dynamic specifications configured for this product yet."
                    : PortalAdmin.extractErrorMessage(jqXHR, "Failed to load specifications");
                $("#productSpecModalBody").empty().append(
                    $("<p>").addClass("text-muted small mb-0").text(msg)
                );
            });
        });

        $tbody.on("click", ".js-discontinue-product", function () {
            if (!isAdmin) {
                return;
            }
            const $btn = $(this);
            const product = productsById[$btn.data("id")];
            if (!product) {
                return;
            }
            if (!window.confirm("Discontinue product " + product.sku + "?")) {
                return;
            }

            $btn.prop("disabled", true);
            PortalAdmin.apiRequest({
                url: "/api/v1/products/" + encodeURIComponent(product.id),
                method: "DELETE"
            }).done(function () {
                PortalAdmin.showAlert($alert, "success", "Product discontinued successfully.");
                loadProducts(currentPage);
            }).fail(function (jqXHR) {
                PortalAdmin.showAlert($alert, "danger", PortalAdmin.extractErrorMessage(jqXHR, "Failed to discontinue product"));
            }).always(function () {
                $btn.prop("disabled", false);
            });
        });

        loadProducts(0);
    });
})(window, window.jQuery);
