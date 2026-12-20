package com.cinema.mockpaymentprovider.service;

import com.cinema.mockpaymentprovider.dto.ApiModels.ApiResult;
import com.cinema.mockpaymentprovider.dto.ApiModels.ErrorResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Provider-side idempotency, as real PSPs implement it. The key record and the payment mutation commit in the
 * <b>same transaction</b>. A concurrent request with the same key blocks on the primary key insert until the
 * first commits, then replays the stored response. The same key with a different body gets 409.
 */
@Component
public class IdempotencyLayer {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;

    public IdempotencyLayer(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.objectMapper = objectMapper;
    }

    public ApiResult execute(String key, String operation, String requestHash, Supplier<ApiResult> action) {
        return tx.execute(status -> {
            int inserted = jdbc.sql("""
                            INSERT INTO provider_idempotency (idempotency_key, operation, request_hash)
                            VALUES (:k, :op, :h) ON CONFLICT (idempotency_key) DO NOTHING
                            """)
                    .param("k", key).param("op", operation).param("h", requestHash).update();
            if (inserted == 0) {
                return replay(key, operation, requestHash);
            }
            ApiResult result = action.get();
            jdbc.sql("UPDATE provider_idempotency SET response_status = :s, response_body = :b WHERE idempotency_key = :k")
                    .param("s", result.status()).param("b", toJson(result.body())).param("k", key).update();
            return result;
        });
    }

    private ApiResult replay(String key, String operation, String requestHash) {
        record Stored(String operation, String hash, Integer status, String body) {
        }
        Stored stored = jdbc.sql("""
                        SELECT operation, request_hash, response_status, response_body
                        FROM provider_idempotency WHERE idempotency_key = :k
                        """)
                .param("k", key)
                .query((rs, i) -> new Stored(rs.getString(1), rs.getString(2), (Integer) rs.getObject(3), rs.getString(4)))
                .single();
        if (!stored.operation().equals(operation) || !stored.hash().equals(requestHash)) {
            return new ApiResult(409, new ErrorResponse("idempotency_conflict",
                    "Idempotency-Key reused with a different request"));
        }
        if (stored.status() == null) {
            return new ApiResult(409, new ErrorResponse("request_in_progress", "Original request still processing"));
        }
        try {
            return new ApiResult(stored.status(), objectMapper.readValue(stored.body(), JsonNode.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt stored idempotent response", e);
        }
    }

    private String toJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
