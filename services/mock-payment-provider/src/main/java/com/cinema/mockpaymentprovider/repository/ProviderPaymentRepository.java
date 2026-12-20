package com.cinema.mockpaymentprovider.repository;

import com.cinema.mockpaymentprovider.model.ProviderPayment;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProviderPaymentRepository extends JpaRepository<ProviderPayment, String> {

    Optional<ProviderPayment> findByMerchantReference(String merchantReference);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProviderPayment p WHERE p.id = :id")
    Optional<ProviderPayment> lockById(@Param("id") String id);

    @Query("SELECT p FROM ProviderPayment p WHERE p.status = com.cinema.mockpaymentprovider.model.ProviderPayment.Status.PENDING "
            + "AND p.confirmAt <= :now")
    List<ProviderPayment> findDueConfirmations(@Param("now") Instant now);

    List<ProviderPayment> findTop50ByOrderByCreatedAtDesc();
}
