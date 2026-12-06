package io.github.wxmc.bootstrap.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.application.port.BillStorage;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.application.port.LoginAttemptStore;
import io.github.wxmc.application.port.JsapiPayParamsPort;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantSecretRepository;
import io.github.wxmc.application.port.MiniProgramSessionPort;
import io.github.wxmc.application.port.MpSessionTokenPort;
import io.github.wxmc.application.port.MpUserRepository;
import io.github.wxmc.application.port.NotifyUrlProvider;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.port.PasswordHasher;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.application.port.ReportDailyRepository;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.application.port.SessionRepository;
import io.github.wxmc.application.port.StoreRepository;
import io.github.wxmc.application.port.TokenIssuer;
import io.github.wxmc.application.port.TotpVerifier;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.service.AuditService;
import io.github.wxmc.application.service.AuthApplicationService;
import io.github.wxmc.application.service.CallbackApplicationService;
import io.github.wxmc.application.service.CertApplicationService;
import io.github.wxmc.application.service.MaintenanceApplicationService;
import io.github.wxmc.application.service.MiniProgramApplicationService;
import io.github.wxmc.application.service.MerchantApplicationService;
import io.github.wxmc.application.service.MerchantSecretApplicationService;
import io.github.wxmc.application.service.NotifyProcessingService;
import io.github.wxmc.application.service.OrderApplicationService;
import io.github.wxmc.application.service.PaymentStateRecorder;
import io.github.wxmc.application.service.ReconcileApplicationService;
import io.github.wxmc.application.service.RefundApplicationService;
import io.github.wxmc.application.service.ReportApplicationService;
import io.github.wxmc.application.service.StoreApplicationService;
import io.github.wxmc.application.service.UserAdminApplicationService;
import io.github.wxmc.application.support.IdempotencyService;
import io.github.wxmc.application.support.NotifyTaskCodec;
import io.github.wxmc.application.support.RiskControlService;
import io.github.wxmc.application.support.TradeNoGenerator;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 应用层装配。
 *
 * <p>为什么不用 {@code @Service} 注解应用层：那会让 application 模块被迫依赖 spring-context，
 * 也让"用例可以在单元测试里 new 出来"这件事变得需要额外脚手架。
 * 代价是这里要显式写一遍装配——这恰恰是好事：架构边界看得见。</p>
 */
@Configuration(proxyBeanMethods = false)
public class CoreBeansConfiguration {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    @Bean
    public TradeNoGenerator tradeNoGenerator() {
        return new TradeNoGenerator();
    }

    @Bean
    public IdempotencyService idempotencyService(io.github.wxmc.application.port.IdempotencyStore store) {
        return new IdempotencyService(store);
    }

    @Bean
    public NotifyTaskCodec notifyTaskCodec(ObjectMapper objectMapper) {
        return new NotifyTaskCodec(objectMapper);
    }

    @Bean
    public RiskControlService riskControlService(RefundOrderRepository refundOrderRepository) {
        return new RiskControlService(refundOrderRepository);
    }

    @Bean
    public AuditService auditService(AuditLogRepository auditLogRepository, ObjectMapper objectMapper) {
        return new AuditService(auditLogRepository, objectMapper);
    }

    @Bean
    public PaymentStateRecorder paymentStateRecorder(PaymentOrderRepository paymentOrderRepository,
                                                     AuditService auditService,
                                                     LiveMetricsCache liveMetricsCache,
                                                     TransactionTemplate transactionTemplate, Clock clock) {
        return new PaymentStateRecorder(paymentOrderRepository, auditService, liveMetricsCache,
            transactionTemplate, clock);
    }

    @Bean
    public MerchantApplicationService merchantApplicationService(MerchantRepository merchantRepository,
                                                                 MerchantCertRepository merchantCertRepository,
                                                                 AuditService auditService,
                                                                 TransactionTemplate transactionTemplate,
                                                                 Clock clock) {
        return new MerchantApplicationService(merchantRepository, merchantCertRepository, auditService,
            transactionTemplate, clock);
    }

    /**
     * 门店用例。门店是商户主档的从属维度（企划书 7.1 / 13.7），
     * 因此依赖商户仓储做"商户必须存在"的前置校验。
     */
    @Bean
    public StoreApplicationService storeApplicationService(StoreRepository storeRepository,
                                                           MerchantRepository merchantRepository,
                                                           AuditService auditService,
                                                           TransactionTemplate transactionTemplate, Clock clock) {
        return new StoreApplicationService(storeRepository, merchantRepository, auditService,
            transactionTemplate, clock);
    }

    @Bean
    public MerchantSecretApplicationService merchantSecretApplicationService(MerchantRepository merchantRepository,
                                                                             MerchantSecretRepository secretRepository,
                                                                             SecretCipher secretCipher,
                                                                             AuditService auditService,
                                                                             TransactionTemplate transactionTemplate,
                                                                             Clock clock) {
        return new MerchantSecretApplicationService(merchantRepository, secretRepository, secretCipher, auditService,
            transactionTemplate, clock);
    }

    @Bean
    public CertApplicationService certApplicationService(MerchantCertRepository merchantCertRepository,
                                                         MerchantRepository merchantRepository,
                                                         SecretCipher secretCipher, AuditService auditService,
                                                         TransactionTemplate transactionTemplate, Clock clock) {
        return new CertApplicationService(merchantCertRepository, merchantRepository, secretCipher, auditService,
            transactionTemplate, clock);
    }

    @Bean
    public OrderApplicationService orderApplicationService(PaymentOrderRepository paymentOrderRepository,
                                                           RefundOrderRepository refundOrderRepository,
                                                           MerchantApplicationService merchantService,
                                                           ChannelRegistry channelRegistry, AuditService auditService,
                                                           PaymentStateRecorder recorder,
                                                           TransactionTemplate transactionTemplate, Clock clock,
                                                           TradeNoGenerator tradeNoGenerator) {
        return new OrderApplicationService(paymentOrderRepository, refundOrderRepository, merchantService,
            channelRegistry, auditService, recorder, transactionTemplate, clock,
            tradeNoGenerator::nextOrderNo);
    }

    @Bean
    public RefundApplicationService refundApplicationService(RefundOrderRepository refundOrderRepository,
                                                             PaymentOrderRepository paymentOrderRepository,
                                                             MerchantApplicationService merchantService,
                                                             ChannelRegistry channelRegistry,
                                                             RiskControlService riskControlService,
                                                             AuditService auditService,
                                                             PaymentStateRecorder recorder,
                                                             TransactionTemplate transactionTemplate, Clock clock,
                                                             TradeNoGenerator tradeNoGenerator) {
        return new RefundApplicationService(refundOrderRepository, paymentOrderRepository, merchantService,
            channelRegistry, riskControlService, auditService, recorder, transactionTemplate, clock,
            tradeNoGenerator);
    }

    @Bean
    public CallbackApplicationService callbackApplicationService(MerchantRepository merchantRepository,
                                                                 MerchantCertRepository merchantCertRepository,
                                                                 ChannelRegistry channelRegistry,
                                                                 NotifyLogRepository notifyLogRepository,
                                                                 EventQueue eventQueue,
                                                                 NotifyTaskCodec notifyTaskCodec, Clock clock) {
        return new CallbackApplicationService(merchantRepository, merchantCertRepository, channelRegistry,
            notifyLogRepository, eventQueue, notifyTaskCodec, clock);
    }

    @Bean
    public NotifyProcessingService notifyProcessingService(NotifyLogRepository notifyLogRepository,
                                                           PaymentOrderRepository paymentOrderRepository,
                                                           RefundOrderRepository refundOrderRepository,
                                                           RefundApplicationService refundApplicationService,
                                                           PaymentStateRecorder recorder,
                                                           NotifyTaskCodec notifyTaskCodec, Clock clock) {
        return new NotifyProcessingService(notifyLogRepository, paymentOrderRepository, refundOrderRepository,
            refundApplicationService, recorder, notifyTaskCodec, clock);
    }

    @Bean
    public ReconcileApplicationService reconcileApplicationService(ReconcileRepository reconcileRepository,
                                                                   MerchantApplicationService merchantService,
                                                                   ChannelRegistry channelRegistry,
                                                                   BillStorage billStorage,
                                                                   PaymentOrderRepository paymentOrderRepository,
                                                                   RefundOrderRepository refundOrderRepository,
                                                                   OrderApplicationService orderService,
                                                                   RefundApplicationService refundService,
                                                                   PaymentStateRecorder recorder,
                                                                   AuditService auditService,
                                                                   TransactionTemplate transactionTemplate,
                                                                   Clock clock) {
        return new ReconcileApplicationService(reconcileRepository, merchantService, channelRegistry, billStorage,
            paymentOrderRepository, refundOrderRepository, orderService, refundService, recorder, auditService,
            transactionTemplate, clock);
    }

    @Bean
    public ReportApplicationService reportApplicationService(PaymentOrderRepository paymentOrderRepository,
                                                             RefundOrderRepository refundOrderRepository,
                                                             ReportDailyRepository reportDailyRepository,
                                                             LiveMetricsCache liveMetricsCache,
                                                             MerchantRepository merchantRepository,
                                                             MerchantCertRepository merchantCertRepository,
                                                             ReconcileRepository reconcileRepository,
                                                             TransactionTemplate transactionTemplate, Clock clock) {
        return new ReportApplicationService(paymentOrderRepository, refundOrderRepository, reportDailyRepository,
            liveMetricsCache, merchantRepository, merchantCertRepository, reconcileRepository,
            transactionTemplate, clock);
    }

    @Bean
    public AuthApplicationService authApplicationService(UserRepository userRepository,
                                                         SessionRepository sessionRepository,
                                                         LoginAttemptStore loginAttemptStore,
                                                         PasswordHasher passwordHasher, TotpVerifier totpVerifier,
                                                         TokenIssuer tokenIssuer, SecretCipher secretCipher,
                                                         AuditService auditService, Clock clock) {
        return new AuthApplicationService(userRepository, sessionRepository, loginAttemptStore, passwordHasher,
            totpVerifier, tokenIssuer, secretCipher, auditService, clock);
    }

    /**
     * 回调地址由部署配置决定，前端无法指定（防 SSRF / 回调劫持）。
     */
    @Bean
    public NotifyUrlProvider notifyUrlProvider(
        @org.springframework.beans.factory.annotation.Value("${wxmc.wechat.notify-url-template:}")
        String template) {
        return merchantId -> template.replace("{merchantId}", String.valueOf(merchantId));
    }

    @Bean
    public MiniProgramApplicationService miniProgramApplicationService(MerchantRepository merchantRepository,
                                                                       StoreRepository storeRepository,
                                                                       MpUserRepository mpUserRepository,
                                                                       MiniProgramSessionPort miniProgramSessionPort,
                                                                       MpSessionTokenPort mpSessionTokenPort,
                                                                       JsapiPayParamsPort jsapiPayParamsPort,
                                                                       OrderApplicationService orderApplicationService,
                                                                       PaymentOrderRepository paymentOrderRepository,
                                                                       NotifyUrlProvider notifyUrlProvider, Clock clock) {
        return new MiniProgramApplicationService(merchantRepository, storeRepository, mpUserRepository,
            miniProgramSessionPort, mpSessionTokenPort, jsapiPayParamsPort, orderApplicationService,
            paymentOrderRepository, notifyUrlProvider, clock);
    }

    @Bean
    public UserAdminApplicationService userAdminApplicationService(UserRepository userRepository,
                                                                   SessionRepository sessionRepository,
                                                                   PasswordHasher passwordHasher,
                                                                   AuditService auditService, Clock clock) {
        return new UserAdminApplicationService(userRepository, sessionRepository, passwordHasher, auditService,
            clock);
    }

    @Bean
    public MaintenanceApplicationService maintenanceApplicationService(PaymentOrderRepository paymentOrderRepository,
                                                                       MerchantApplicationService merchantService,
                                                                       OrderApplicationService orderService,
                                                                       RefundApplicationService refundService,
                                                                       CertApplicationService certService,
                                                                       ReconcileApplicationService reconcileService,
                                                                       ReportApplicationService reportService,
                                                                       NotifyProcessingService notifyProcessing,
                                                                       CallbackApplicationService callbackService,
                                                                       AuditService auditService,
                                                                       EventQueue eventQueue,
                                                                       Clock clock) {
        return new MaintenanceApplicationService(paymentOrderRepository, merchantService, orderService,
            refundService, certService, reconcileService, reportService, notifyProcessing, callbackService,
            auditService, eventQueue, clock);
    }
}
