package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.CreateMerchantCommand;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.money.Rate;
import io.github.wxmc.domain.rbac.DataScope;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 商户接入用例（P0 模块一）。
 *
 * <p>这一层负责三件容易漏的事：</p>
 * <ol>
 *   <li>启用前强制校验证书与 sub_appid 绑定（来自小程序实战踩坑，企划书 10.1 ②）；</li>
 *   <li>服务商/特约商户的渠道参数组装（普通模式与服务商模式参数完全不同）；</li>
 *   <li>所有状态变更写审计（含 before/after，便于事后回答"谁改的"）。</li>
 * </ol>
 */
public class MerchantApplicationService {

    /** 单次列表返回上限，防止"一次拉全量"打爆内存与前端。 */
    private static final int LIST_LIMIT = 500;

    private final MerchantRepository merchants;
    private final MerchantCertRepository certs;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public MerchantApplicationService(MerchantRepository merchants, MerchantCertRepository certs,
                                      AuditService audit, TransactionTemplate tx, Clock clock) {
        this.merchants = merchants;
        this.certs = certs;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    public Merchant create(CreateMerchantCommand command, AuditContext context) {
        Objects.requireNonNull(command, "command");
        Instant now = clock.instant();
        Merchant merchant = Merchant.builder()
            .merchantNo(command.merchantNo())
            .name(command.merchantName())
            .type(command.merchantType() == null ? MerchantType.NORMAL : command.merchantType())
            .parentMerchantId(command.parentMerchantId())
            .appId(command.appId())
            .subAppId(command.subAppId())
            .subAppIdBound(command.subAppId() != null && !command.subAppId().isBlank())
            .feeRateBp(Rate.ofBasisPoints(command.feeRateBp()).basisPoints())
            .contactName(command.contactName())
            .createdAt(now)
            .updatedAt(now)
            .build();
        return tx.execute(status -> {
            merchants.findByMerchantNo(merchant.merchantNo()).ifPresent(existing -> {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "商户号已存在: " + existing.merchantNo());
            });
            long id = merchants.insert(merchant);
            // 回读已落库的聚合：仓储生成的 id 必须回填到返回对象，
            // 否则接口返回 id=0，前端点"详情"会 404（真实踩到的坑）。
            Merchant persisted = merchants.findById(id)
                .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户写入后回读失败"));
            audit.success(context, AuditAction.MERCHANT_CREATE, "MERCHANT", persisted.merchantNo(),
                null, snapshot(persisted));
            return persisted;
        });
    }

    /**
     * 启用商户。{@code hasActiveCert} 由证书仓储判定，避免应用层猜测证书状态。
     */
    public Merchant enable(long merchantId, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> {
            Merchant merchant = requireForUpdate(merchantId);
            Map<String, Object> before = snapshot(merchant);
            boolean hasCert = certs.findActiveByMerchant(merchantId).isPresent();
            merchant.activate(hasCert, now);
            merchants.update(merchant);
            audit.success(context, AuditAction.MERCHANT_ENABLE, "MERCHANT", merchant.merchantNo(),
                before, snapshot(merchant));
            return merchant;
        });
    }

    public Merchant disable(long merchantId, String reason, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> {
            Merchant merchant = requireForUpdate(merchantId);
            Map<String, Object> before = snapshot(merchant);
            merchant.disable(reason, now);
            merchants.update(merchant);
            audit.success(context, AuditAction.MERCHANT_DISABLE, "MERCHANT", merchant.merchantNo(),
                before, snapshot(merchant));
            return merchant;
        });
    }

    public Merchant updateFeeRate(long merchantId, int feeRateBp, AuditContext context) {
        Instant now = clock.instant();
        Rate rate = Rate.ofBasisPoints(feeRateBp);
        return tx.execute(status -> {
            Merchant merchant = requireForUpdate(merchantId);
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("feeRateBp", merchant.feeRateBp());
            merchant.updateFeeRate(rate, now);
            merchants.update(merchant);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("feeRateBp", merchant.feeRateBp());
            audit.success(context, AuditAction.MERCHANT_UPDATE, "MERCHANT", merchant.merchantNo(), before, after);
            return merchant;
        });
    }

    public Merchant bindSubAppId(long merchantId, String subAppId, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> {
            Merchant merchant = requireForUpdate(merchantId);
            Map<String, Object> before = snapshot(merchant);
            merchant.bindSubAppId(subAppId, now);
            merchants.update(merchant);
            audit.success(context, AuditAction.MERCHANT_UPDATE, "MERCHANT", merchant.merchantNo(),
                before, snapshot(merchant));
            return merchant;
        });
    }

    public Merchant get(long merchantId, DataScope scope) {
        Merchant merchant = merchants.findById(merchantId)
            .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
        scope.requireMerchantAccess(merchantId);
        return merchant;
    }

    public List<Merchant> list(DataScope scope, int limit) {
        int effective = Math.min(limit <= 0 ? LIST_LIMIT : limit, LIST_LIMIT);
        return merchants.list(scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL,
            List.copyOf(scope.merchantIds()), effective);
    }

    /**
     * 组装渠道调用上下文。
     *
     * <p>特约商户必须带出所属服务商的商户号，否则服务商模式接口缺 {@code sp_mchid} 会直接失败。</p>
     */
    public ChannelContext channelContext(Merchant merchant) {
        String serviceProviderNo = null;
        if (merchant.type() == MerchantType.SUB_MERCHANT) {
            Long parentId = merchant.parentMerchantId();
            if (parentId == null) {
                throw new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "特约商户缺少所属服务商");
            }
            Merchant provider = merchants.findById(parentId)
                .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "所属服务商不存在"));
            serviceProviderNo = provider.merchantNo();
        } else if (merchant.type() == MerchantType.SERVICE_PROVIDER) {
            serviceProviderNo = merchant.merchantNo();
        }
        return new ChannelContext(merchant.id(), merchant.merchantNo(), merchant.type(),
            serviceProviderNo, merchant.appId(), merchant.subAppId());
    }

    private Merchant requireForUpdate(long merchantId) {
        return merchants.findByIdForUpdate(merchantId)
            .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
    }

    private Map<String, Object> snapshot(Merchant merchant) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("merchantNo", merchant.merchantNo());
        map.put("status", merchant.status().name());
        map.put("feeRateBp", merchant.feeRateBp());
        map.put("subAppIdBound", merchant.subAppIdBound());
        return map;
    }

    /** 供报表/对账任务使用：所有可用商户（带数据范围校验由调用方负责）。 */
    public List<Merchant> allActive() {
        return merchants.findAllActive().stream()
            .filter(m -> m.status() == MerchantStatus.ACTIVE)
            .toList();
    }
}
