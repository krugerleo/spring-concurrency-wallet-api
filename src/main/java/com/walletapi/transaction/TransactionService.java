package com.walletapi.transaction;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final TransactionWriter transactionWriter;
    private final RequestHasher requestHasher;

    public Transaction transfer(TransactionRequestDTO request) {
        String requestHash = requestHasher.hash(request);

        return transactionRepository.findByIdempotencyKey(request.idempotencyKey())
                .map(existing -> replay(existing, requestHash))
                .orElseGet(() -> writeOrReplay(request, requestHash));
    }

    private Transaction writeOrReplay(TransactionRequestDTO request, String requestHash) {
        try {
            return transactionWriter.write(request, requestHash);
        } catch (DataIntegrityViolationException e) {
            log.warn("Idempotency key {} was already recorded; returning the existing transaction",
                    request.idempotencyKey());
            Transaction existing = transactionRepository.findByIdempotencyKey(request.idempotencyKey())
                    .orElseThrow(() -> e);
            return replay(existing, requestHash);
        }
    }

    private Transaction replay(Transaction existing, String requestHash) {
        if (!requestHash.equals(existing.getRequestHash())) {
            throw new IdempotencyConflictException(existing.getIdempotencyKey());
        }
        return existing;
    }
}
