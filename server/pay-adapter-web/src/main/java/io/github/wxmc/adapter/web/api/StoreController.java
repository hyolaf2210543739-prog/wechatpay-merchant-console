package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.service.StoreApplicationService;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.store.Store;
import io.github.wxmc.domain.store.StoreStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门店管理接口（支撑企划书 10.8 能力 5「门店/商户列表」与 13.7 门店业绩归属）。
 *
 * <p><b>为什么读权限是 {@code MERCHANT_READ}、写权限是 {@code MERCHANT_MANAGE}</b>：
 * 门店是商户主档的从属维度，单独造一套 {@code store:read}/{@code store:manage} 权限点会让
 * 已有角色的授权矩阵出现"能看到商户但看不到它的门店"这种半残状态；
 * 真正的隔离靠<b>数据范围</b>（{@link DataScope}）而不是权限点——店长能进这个接口，
 * 但只能看到自己那几家店。</p>
 *
 * <p><b>为什么每个方法都显式 {@code requireMerchantAccess}</b>：应用层也会校验一次（纵深防御），
 * 这里先校验的意义是"越权请求不必进事务、不必拼 SQL"。两处校验用的是同一个
 * {@link DataScope}（只来自令牌，绝不接受前端传入）。</p>
 */
@RestController
@RequestMapping("/api/v1/stores")
public class StoreController {

    /** 列表默认条数：门店是做切换/管理用的列表，不是导出接口。 */
    private static final int DEFAULT_LIMIT = 100;
    /** 字典接口单次返回上限（超过则截断并显式告知）。 */
    private static final int DICT_LIMIT = 2000;

    private final StoreApplicationService storeService;

    public StoreController(StoreApplicationService storeService) {
        this.storeService = storeService;
    }

    /**
     * 门店列表。
     *
     * <p>{@code merchantId} 声明为可空再自行判空，是为了得到 400 {@code 10001}
     * 而不是框架抛的 500——缺参数属于调用方错误，不该按服务端故障上报。</p>
     */
    @GetMapping
    @RequirePermission(Permission.MERCHANT_READ)
    public ApiResponse<List<StoreView>> list(@RequestParam(required = false) Long merchantId,
                                             @RequestParam(required = false, defaultValue = "false")
                                             boolean includeDisabled,
                                             @RequestParam(required = false, defaultValue = "100") int limit) {
        if (merchantId == null || merchantId <= 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "merchantId 必填");
        }
        DataScope scope = CurrentUser.dataScope();
        scope.requireMerchantAccess(merchantId);
        List<StoreView> views = storeService.list(merchantId, includeDisabled,
            limit <= 0 ? DEFAULT_LIMIT : limit, scope).stream().map(StoreView::of).toList();
        return ApiResponse.ok(views, TraceIdFilter.currentTraceId());
    }

    /** 新建门店（编码在商户内唯一，创建后返回的是回读结果，带真实 id）。 */
    /**
     * 门店字典：把数据范围内的门店一次性取回（id → 名称/编码）。
     *
     * <p>为什么需要它：订单与报表只存 {@code store_id}，跨商户列表若逐条反查门店要打 N 次请求。
     * 字典接口既解决展示，也避免前端自己拼缓存。</p>
     */
    @GetMapping("/dict")
    @RequirePermission(Permission.MERCHANT_READ)
    public ApiResponse<StoreDict> dict(@RequestParam(required = false) Long merchantId) {
        DataScope scope = CurrentUser.dataScope();
        if (merchantId != null) {
            scope.requireMerchantAccess(merchantId);
            var stores = storeService.list(merchantId, true, DICT_LIMIT, scope);
            return ApiResponse.ok(new StoreDict(stores.stream().map(StoreView::of).toList(), false),
                TraceIdFilter.currentTraceId());
        }
        var dictionary = storeService.dict(scope, DICT_LIMIT);
        return ApiResponse.ok(new StoreDict(dictionary.items().stream().map(StoreView::of).toList(),
            dictionary.truncated()), TraceIdFilter.currentTraceId());
    }

    @PostMapping
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<StoreView> create(@Valid @RequestBody CreateStoreRequest request,
                                         HttpServletRequest http) {
        DataScope scope = CurrentUser.dataScope();
        scope.requireMerchantAccess(request.merchantId());
        Store store = storeService.create(request.merchantId(), request.storeCode(), request.storeName(),
            scope, AuditContexts.of(http));
        return ApiResponse.ok(StoreView.of(store), TraceIdFilter.currentTraceId());
    }

    /**
     * 修改门店：改名称、启停用（两者可同时给出，各写一条审计）。
     *
     * <p>不提供"改编码"：编码是历史报表的对外标识（见 {@code Store} 类注释）。</p>
     */
    @PatchMapping("/{id}")
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<StoreView> update(@PathVariable long id, @RequestBody UpdateStoreRequest request,
                                        HttpServletRequest http) {
        if (request.storeName() == null && request.status() == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "至少需要提供 storeName 或 status");
        }
        DataScope scope = CurrentUser.dataScope();
        var context = AuditContexts.of(http);
        Store store = storeService.get(id, scope);
        if (request.storeName() != null) {
            store = storeService.rename(id, request.storeName(), scope, context);
        }
        if (request.status() != null) {
            store = request.status() == StoreStatus.ACTIVE
                ? storeService.enable(id, scope, context)
                : storeService.disable(id, scope, context);
        }
        return ApiResponse.ok(StoreView.of(store), TraceIdFilter.currentTraceId());
    }

    /**
     * 门店字典（含截断标记）。
     *
     * @param truncated 是否因达到上限被截断（前端应提示"门店过多，请按商户筛选"）
     */
    public record StoreDict(List<StoreView> items, boolean truncated) {
    }

    /** 门店视图（前端契约；{@code version} 供将来做"编辑冲突"提示）。 */
    public record StoreView(long id, long merchantId, String storeCode, String storeName, String status,
                            int version, Instant createdAt, Instant updatedAt) {

        public static StoreView of(Store store) {
            return new StoreView(store.id(), store.merchantId(), store.storeCode(), store.storeName(),
                store.status().name(), store.version(), store.createdAt(), store.updatedAt());
        }
    }

    /** 新建门店请求。 */
    public record CreateStoreRequest(
        @NotNull Long merchantId,
        @NotBlank String storeCode,
        @NotBlank String storeName
    ) {
    }

    /** 修改门店请求（字段可选，但至少给一个）。 */
    public record UpdateStoreRequest(String storeName, StoreStatus status) {
    }
}
