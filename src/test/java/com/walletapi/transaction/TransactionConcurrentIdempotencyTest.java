package com.walletapi.transaction;

import com.walletapi.wallet.Wallet;
import com.walletapi.wallet.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
class TransactionConcurrentIdempotencyTest {

    private static final int THREADS = 100;
    private static final String KEY = "same-key-123";
    private static final BigDecimal AMOUNT = new BigDecimal("10.00");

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
    void sameKeyConcurrentRequestsShouldProduceOneTransactionAndSameResponse() throws InterruptedException {
        TransactionRequestDTO request = new TransactionRequestDTO(
                sourceId, destinationId, AMOUNT, KEY);
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Transaction>> futures = new ArrayList<>();

        for (int i = 0; i < THREADS; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return transactionService.transfer(request);
            }));
        }

        ready.await();
        start.countDown();

        executor.shutdown();
        executor.awaitTermination(60, TimeUnit.SECONDS);

        List<Transaction> successes = new ArrayList<>();
        List<Throwable> failures = new ArrayList<>();

        for (Future<Transaction> future : futures) {
            try {
                successes.add(future.get());
            } catch (ExecutionException e) {
                failures.add(e.getCause() != null ? e.getCause() : e);
            }
        }

        System.out.println("Sucessos: " + successes.size());
        System.out.println("Falhas: " + failures.size());
        failures.stream()
                .limit(5)
                .forEach(f -> System.out.println(" - " + f));

        assertAll(
                () -> assertEquals(0, failures.size(),
                        () -> "Falhas inesperadas:\n" + failures.stream()
                                .limit(5)
                                .map(Throwable::toString)
                                .collect(Collectors.joining("\n"))),

                () -> assertEquals(THREADS, successes.size(),
                        "Todas as requisições deveriam devolver uma resposta"),

                () -> assertEquals(1L, transactionRepository.count(),
                        "Deve existir apenas uma transferência no banco"),

                () -> assertEquals(1L, successes.stream()
                                .map(Transaction::getId)
                                .distinct()
                                .count(),
                        "Todas as respostas deveriam apontar para a mesma transação")
        );

        Wallet sourceAfter = walletRepository.findById(sourceId).orElseThrow();
        Wallet destinationAfter = walletRepository.findById(destinationId).orElseThrow();

        assertEquals(0, new BigDecimal("990.00").compareTo(sourceAfter.getBalance()),
                "A origem deveria ser debitada uma única vez");
        assertEquals(0, new BigDecimal("1010.00").compareTo(destinationAfter.getBalance()),
                "O destino deveria ser creditado uma única vez");
    }
}