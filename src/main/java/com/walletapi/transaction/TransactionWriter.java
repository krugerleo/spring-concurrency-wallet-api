package com.walletapi.transaction;

import com.walletapi.wallet.Wallet;
import com.walletapi.wallet.WalletRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class TransactionWriter {

    private final TransactionRepository transactionRepository;
    private final WalletRepository walletRepository;

    @Transactional
    public Transaction write(TransactionRequestDTO request, String requestHash) {
        Wallet sourceWallet = walletRepository.findByIdWithLock(request.sourceWallet()).orElseThrow(
                () -> new IllegalArgumentException("Source wallet not found.")
        );
        Wallet destinationWallet = walletRepository.findByIdWithLock(request.destinationWallet()).orElseThrow(
                () -> new IllegalArgumentException("Destination wallet not found.")
        );

        if (sourceWallet.getBalance().compareTo(request.amount()) < 0) {
            throw new IllegalArgumentException("Insufficient funds.");
        }

        sourceWallet.setBalance(sourceWallet.getBalance().subtract(request.amount()));
        destinationWallet.setBalance(destinationWallet.getBalance().add(request.amount()));

        Transaction transaction = new Transaction();
        transaction.setIdempotencyKey(request.idempotencyKey());
        transaction.setWalletSource(sourceWallet);
        transaction.setWalletDestination(destinationWallet);
        transaction.setAmount(request.amount());
        transaction.setDate(LocalDateTime.now());
        transaction.setRequestHash(requestHash);

        return transactionRepository.saveAndFlush(transaction);
    }
}
