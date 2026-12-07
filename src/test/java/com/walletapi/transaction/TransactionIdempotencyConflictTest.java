package com.walletapi.transaction;

import com.walletapi.wallet.Wallet;
import com.walletapi.wallet.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
class TransactionIdempotencyConflictTest {

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    private Long sourceId;
    private Long destinationId;

    @BeforeEach
    void setUp() {
        transactionRepository.deleteAll();
        walletRepository.deleteAll();

        Wallet source = new Wallet();
        source.setBalance(new BigDecimal("1000.00"));
        source = walletRepository.save(source);
        sourceId = source.getId();

        Wallet destination = new Wallet();
        destination.setBalance(new BigDecimal("1000.00"));
        destination = walletRepository.save(destination);
        destinationId = destination.getId();
    }

    @Test
    void sameKeyWithDifferentPayloadShouldBeRejected() {
        transactionService.transfer(new TransactionRequestDTO(
                sourceId, destinationId, new BigDecimal("10.00"), "key-conflict"));

        assertThrows(IdempotencyConflictException.class, () ->
                transactionService.transfer(new TransactionRequestDTO(
                        sourceId, destinationId, new BigDecimal("500.00"), "key-conflict")));

        assertEquals(1, transactionRepository.count());

        BigDecimal sourceBalance = walletRepository.findById(sourceId).orElseThrow().getBalance();
        BigDecimal destinationBalance = walletRepository.findById(destinationId).orElseThrow().getBalance();

        assertEquals(0, new BigDecimal("990.00").compareTo(sourceBalance));
        assertEquals(0, new BigDecimal("1010.00").compareTo(destinationBalance));
    }

    @Test
    void sameKeyWithSamePayloadShouldReplay() {
        TransactionRequestDTO request = new TransactionRequestDTO(
                sourceId, destinationId, new BigDecimal("10.00"), "key-replay");

        Transaction first = transactionService.transfer(request);
        Transaction second = transactionService.transfer(request);

        assertEquals(first.getId(), second.getId());
        assertEquals(1, transactionRepository.count());
    }

    @Test
    void sameKeyWithEquivalentAmountShouldReplay() {
        Transaction first = transactionService.transfer(new TransactionRequestDTO(
                sourceId, destinationId, new BigDecimal("10.0"), "key-scale"));

        Transaction second = transactionService.transfer(new TransactionRequestDTO(
                sourceId, destinationId, new BigDecimal("10.00"), "key-scale"));

        assertEquals(first.getId(), second.getId());
        assertEquals(1, transactionRepository.count());
    }
}
