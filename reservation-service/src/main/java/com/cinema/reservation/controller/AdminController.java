package com.cinema.reservation.controller;

import com.cinema.reservation.repository.OutboxRepository.OutboxSummary;
import com.cinema.reservation.repository.OutboxRepository;
import com.cinema.reservation.scheduler.HoldExpiryJob;
import com.cinema.reservation.scheduler.PaymentReconciler;
import com.cinema.reservation.scheduler.SagaRecoveryJob;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Operator endpoints (ROLE_ADMIN): dead-letter inspection and replay, plus on-demand job runs for demos. */
@RestController
@RequestMapping("/api/v1/admin")
@Validated
@Tag(name = "Operations")
@SecurityRequirement(name = "bearer")
public class AdminController {

    private final OutboxRepository outbox;
    private final PaymentReconciler reconciler;
    private final HoldExpiryJob expiryJob;
    private final SagaRecoveryJob recoveryJob;

    public AdminController(OutboxRepository outbox, PaymentReconciler reconciler, HoldExpiryJob expiryJob,
                           SagaRecoveryJob recoveryJob) {
        this.outbox = outbox;
        this.reconciler = reconciler;
        this.expiryJob = expiryJob;
        this.recoveryJob = recoveryJob;
    }

    @GetMapping("/outbox")
    @Operation(summary = "List outbox events by status (PENDING, DELIVERED, DEAD)")
    public List<OutboxSummary> outbox(@RequestParam(defaultValue = "DEAD")
                                      @Pattern(regexp = "PENDING|DELIVERED|DEAD") String status) {
        return outbox.list(status, 100);
    }

    @PostMapping("/outbox/replay-dead")
    @Operation(summary = "Replay all dead-lettered outbox events")
    public Map<String, Integer> replayDead() {
        return Map.of("replayed", outbox.replayDead());
    }

    @PostMapping("/jobs/reconcile")
    @Operation(summary = "Run payment reconciliation now")
    public Map<String, String> reconcile() {
        reconciler.run();
        return Map.of("status", "done");
    }

    @PostMapping("/jobs/expire-holds")
    @Operation(summary = "Run hold expiry now")
    public Map<String, Integer> expire() {
        return Map.of("expired", expiryJob.expireBatch());
    }

    @PostMapping("/jobs/recover")
    @Operation(summary = "Run saga recovery now")
    public Map<String, String> recover() {
        recoveryJob.run();
        return Map.of("status", "done");
    }
}
