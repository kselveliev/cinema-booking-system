package com.cinema.mockpaymentprovider.controller;

import com.cinema.mockpaymentprovider.dto.ApiModels.PaymentResponse;
import com.cinema.mockpaymentprovider.model.FailureMode;
import com.cinema.mockpaymentprovider.repository.ProviderPaymentRepository;
import com.cinema.mockpaymentprovider.service.FailureInjector.FailureConfig;
import com.cinema.mockpaymentprovider.service.FailureInjector.Operation;
import com.cinema.mockpaymentprovider.service.FailureInjector;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Development-only failure injection. Double-gated: the bean exists only when the Spring profile
 * {@code dev-failure-injection} is active <b>and</b> {@code provider.admin.enabled=true}. A production deployment
 * (default profile) has no such endpoint at all: it returns 404, not 403. Requests also need the API key (ApiKeyFilter).
 */
@RestController
@RequestMapping("/admin")
@Profile("dev-failure-injection")
@ConditionalOnProperty(name = "provider.admin.enabled", havingValue = "true")
public class AdminController {

    public record FailureModeRequest(@NotNull FailureMode mode,
                                     @Min(0) @Max(120_000) long delayMs,
                                     @DecimalMin("0.0") @DecimalMax("1.0") double probability,
                                     Set<Operation> operations) {
    }

    private final FailureInjector injector;
    private final ProviderPaymentRepository payments;

    public AdminController(FailureInjector injector, ProviderPaymentRepository payments) {
        this.injector = injector;
        this.payments = payments;
    }

    @GetMapping("/failure-mode")
    public FailureConfig current() {
        return injector.current();
    }

    @PostMapping("/failure-mode")
    public FailureConfig set(@Valid @RequestBody FailureModeRequest request) {
        Set<Operation> ops = request.operations() == null || request.operations().isEmpty()
                ? EnumSet.noneOf(Operation.class) : EnumSet.copyOf(request.operations());
        injector.set(new FailureConfig(request.mode(), request.delayMs(), request.probability(), ops));
        return injector.current();
    }

    @PostMapping("/reset")
    public FailureConfig reset() {
        injector.reset();
        return injector.current();
    }

    @GetMapping("/payments")
    public List<PaymentResponse> recent() {
        return payments.findTop50ByOrderByCreatedAtDesc().stream().map(PaymentResponse::of).toList();
    }
}
