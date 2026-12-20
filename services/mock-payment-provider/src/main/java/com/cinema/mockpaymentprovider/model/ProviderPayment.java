package com.cinema.mockpaymentprovider.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

@Entity
@Table(name = "provider_payment")
public class ProviderPayment {

    public enum Status { PENDING, AUTHORIZED, CAPTURED, DECLINED, CANCELLED, REFUNDED }

    @Id
    private String id;
    @Column(name = "merchant_reference")
    private String merchantReference;
    @Column(name = "amount_minor")
    private long amountMinor;
    private String currency;
    @Enumerated(EnumType.STRING)
    private Status status;
    @Column(name = "decline_code")
    private String declineCode;
    @Column(name = "confirm_at")
    private Instant confirmAt;
    @Version
    private long version;
    @Column(name = "created_at")
    private Instant createdAt;
    @Column(name = "updated_at")
    private Instant updatedAt;

    protected ProviderPayment() {
    }

    public ProviderPayment(String id, String merchantReference, long amountMinor, String currency, Status status,
                           Instant now) {
        this.id = id;
        this.merchantReference = merchantReference;
        this.amountMinor = amountMinor;
        this.currency = currency;
        this.status = status;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void transitionTo(Status target, Instant now) {
        this.status = target;
        this.updatedAt = now;
    }

    public void decline(String code, Instant now) {
        this.declineCode = code;
        transitionTo(Status.DECLINED, now);
    }

    public void confirmAt(Instant at) {
        this.confirmAt = at;
    }

    public String getId() {
        return id;
    }

    public String getMerchantReference() {
        return merchantReference;
    }

    public long getAmountMinor() {
        return amountMinor;
    }

    public String getCurrency() {
        return currency;
    }

    public Status getStatus() {
        return status;
    }

    public String getDeclineCode() {
        return declineCode;
    }
}
