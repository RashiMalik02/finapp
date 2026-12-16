package com.finapp.finapp.transactions.services;

import com.finapp.finapp.account.entity.Account;
import com.finapp.finapp.account.repo.AccountRepo;
import com.finapp.finapp.auth_users.entity.User;
import com.finapp.finapp.auth_users.services.UserService;
import com.finapp.finapp.enums.AccountStatus;
import com.finapp.finapp.enums.TransactionStatus;
import com.finapp.finapp.enums.TransactionType;
import com.finapp.finapp.exceptions.BadRequestException;
import com.finapp.finapp.exceptions.InsufficientBalanceException;
import com.finapp.finapp.exceptions.InvalidTransactionException;
import com.finapp.finapp.exceptions.NotFoundException;
import com.finapp.finapp.notification.dtos.NotificationDTO;
import com.finapp.finapp.notification.services.NotificationService;
import com.finapp.finapp.res.Response;
import com.finapp.finapp.transactions.dtos.TransactionDTO;
import com.finapp.finapp.transactions.dtos.TransactionRequest;
import com.finapp.finapp.transactions.entity.Transaction;
import com.finapp.finapp.transactions.repo.TransactionRepo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j

public class TransactionServiceImpl implements TransactionService {

    private final TransactionRepo transactionRepo;
    private final AccountRepo accountRepo;
    private final UserService userService;
    private final NotificationService notificationService;
    private final ModelMapper modelMapper;


    @Override
    @Transactional
    public Response<?> createTransaction(TransactionRequest transactionRequest) {
        if (transactionRequest.getAmount() == null || transactionRequest.getAmount().signum() <= 0) {
            throw new InvalidTransactionException("Amount must be greater than zero");
        }

        if (transactionRequest.getTransactionType() == null) {
            throw new InvalidTransactionException("Transaction type is required");
        }

        User currentUser = userService.getCurrentLoggedInUser();

        Transaction transaction = new Transaction();

        transaction.setTransactionType(transactionRequest.getTransactionType());
        transaction.setAmount(transactionRequest.getAmount());
        transaction.setDescription(transactionRequest.getDescription());

        switch (transactionRequest.getTransactionType()) {
            case DEPOSIT -> handleDeposit(transactionRequest, transaction, currentUser);
            case TRANSFER -> handleTransfer(transactionRequest, transaction, currentUser);
            case WITHDRAWAL -> handleWithdrawal(transactionRequest, transaction, currentUser);
            default -> throw new InvalidTransactionException("Invalid transaction type");
        }
        transaction.setStatus(TransactionStatus.SUCCESS);
        Transaction savedTransaction = transactionRepo.save(transaction);

        sendTransactionNotification(savedTransaction);

        return Response.builder()
                .statusCode(HttpStatus.OK.value())
                .message("Transaction successfull!!")
                .build();
    }

    @Override
    public Response<List<TransactionDTO>> getTransactionsForAnAccount(String accountNumber, int page, int size) {
        User user = userService.getCurrentLoggedInUser();

        Account account = accountRepo.findByAccountNumber(accountNumber).orElseThrow(() -> new NotFoundException("Account not found!!"));

        if(!account.getUser().getId().equals(user.getId())) {
            throw new BadRequestException("The account does not belong to authenticated user");
        }

        Pageable pageable = PageRequest.of(page , size, Sort.by("transactionDate").descending());
        Page<Transaction> txns = transactionRepo.findByAccount_AccountNumber(accountNumber, pageable);

        List<TransactionDTO> list = txns.getContent().stream()
                .map(transaction -> modelMapper.map(transaction, TransactionDTO.class))
                .toList();

        return Response.<List<TransactionDTO>>builder()
                .statusCode(HttpStatus.OK.value())
                .message("Transactions retrieved")
                .data(list)
                .meta(Map.of(
                        "currentPage" , txns.getNumber(),
                        "totalItems", txns.getTotalElements(),
                        "totalPages", txns.getTotalPages(),
                        "pageSize", txns.getSize()
                ))
                .build();
    }

    private void handleDeposit(TransactionRequest request, Transaction transaction, User currentUser) {
        Account account = lockAccount(request.getAccountNumber(), "Account not found");
        requireOwnedAndActive(account, currentUser);

        account.setBalance(account.getBalance().add(request.getAmount()));
        transaction.setAccount(account);
        accountRepo.save(account);
    }

    private void handleWithdrawal(TransactionRequest request, Transaction transaction, User currentUser) {
        Account account = lockAccount(request.getAccountNumber(), "Account not found!!");
        requireOwnedAndActive(account, currentUser);

        if(account.getBalance().compareTo(request.getAmount()) < 0) {
            throw new InsufficientBalanceException("Insufficient balance");
        }

        account.setBalance(account.getBalance().subtract(request.getAmount()));
        transaction.setAccount(account);
        accountRepo.save(account);
    }

    private void handleTransfer(TransactionRequest request, Transaction transaction, User currentUser) {
        String sourceNumber = request.getAccountNumber();
        String destinationNumber = request.getDestinationAccountNumber();

        if (destinationNumber == null || destinationNumber.isBlank()) {
            throw new InvalidTransactionException("Destination account number is required for a transfer");
        }
        if (destinationNumber.equals(sourceNumber)) {
            throw new InvalidTransactionException("Cannot transfer to the same account");
        }

        // Lock both rows in a fixed order (by account number) so two opposite
        // transfers running at the same time can't deadlock each other.
        Account sourceAccount;
        Account destinationAccount;
        if (sourceNumber.compareTo(destinationNumber) < 0) {
            sourceAccount = lockAccount(sourceNumber, "Account not found!!");
            destinationAccount = lockAccount(destinationNumber, "Destination Account not found!!");
        } else {
            destinationAccount = lockAccount(destinationNumber, "Destination Account not found!!");
            sourceAccount = lockAccount(sourceNumber, "Account not found!!");
        }

        requireOwnedAndActive(sourceAccount, currentUser);
        if (destinationAccount.getAccountStatus() != AccountStatus.ACTIVE) {
            throw new InvalidTransactionException("Destination account is not active");
        }

        if(sourceAccount.getBalance().compareTo(request.getAmount()) < 0) {
            throw new InsufficientBalanceException("Insufficient balance");
        }

        //deducting from source account
        sourceAccount.setBalance(sourceAccount.getBalance().subtract(request.getAmount()));
        accountRepo.save(sourceAccount);

        //credited to destination account
        destinationAccount.setBalance(destinationAccount.getBalance().add(request.getAmount()));
        accountRepo.save(destinationAccount);

        transaction.setAccount(sourceAccount);
        transaction.setSourceAccount(sourceAccount.getAccountNumber());
        transaction.setDestinationAccount(destinationAccount.getAccountNumber());
    }

    private Account lockAccount(String accountNumber, String notFoundMessage) {
        if (accountNumber == null || accountNumber.isBlank()) {
            throw new InvalidTransactionException("Account number is required");
        }
        return accountRepo.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new NotFoundException(notFoundMessage));
    }

    private void requireOwnedAndActive(Account account, User currentUser) {
        if (!account.getUser().getId().equals(currentUser.getId())) {
            throw new AccessDeniedException("The account does not belong to the authenticated user");
        }
        if (account.getAccountStatus() != AccountStatus.ACTIVE) {
            throw new InvalidTransactionException("Account is not active");
        }
    }

    private void sendTransactionNotification(Transaction t) {
        User user = t.getAccount().getUser();
        String subject;
        String template;

        Map<String , Object> vars = new HashMap<>();

        vars.put("name", user.getFirstName());
        vars.put("amount", t.getAmount());
        vars.put("accountNumber", t.getAccount().getAccountNumber());
        vars.put("date", t.getTransactionDate());
        vars.put("balance", t.getAccount().getBalance());

        if(t.getTransactionType() == TransactionType.DEPOSIT) {
            subject = "Credit Alert!";
            template = "credit-alert";

            NotificationDTO notificationDTO = NotificationDTO.builder()
                    .recipient(user.getEmail())
                    .subject(subject)
                    .templateName(template)
                    .templateVariables(vars)
                    .build();
            notificationService.sendEmail(notificationDTO, user);
        } else if (t.getTransactionType() == TransactionType.WITHDRAWAL) {
            subject = "Debit Alert!";
            template = "debit-alert";

            NotificationDTO notificationDTO = NotificationDTO.builder()
                    .recipient(user.getEmail())
                    .subject(subject)
                    .templateName(template)
                    .templateVariables(vars)
                    .build();
            notificationService.sendEmail(notificationDTO, user);
        } else if (t.getTransactionType() == TransactionType.TRANSFER) {
            subject = "Debit Alert!";
            template = "debit-alert";

            NotificationDTO notificationDTO = NotificationDTO.builder()
                    .recipient(user.getEmail())
                    .subject(subject)
                    .templateName(template)
                    .templateVariables(vars)
                    .build();
            notificationService.sendEmail(notificationDTO, user);

            Account destinationAccount = accountRepo.findByAccountNumber(t.getDestinationAccount()).orElseThrow(() -> new NotFoundException("Destination Account not found!!"));

            User reciever = destinationAccount.getUser();

            Map<String , Object> rcvrVars = new HashMap<>();

            rcvrVars.put("name", reciever.getFirstName());
            rcvrVars.put("amount", t.getAmount());
            rcvrVars.put("accountNumber", destinationAccount.getAccountNumber());
            rcvrVars.put("date", t.getTransactionDate());
            rcvrVars.put("balance", destinationAccount.getBalance());

            NotificationDTO notificationDTOForRcvrs = NotificationDTO.builder()
                    .recipient(reciever.getEmail())
                    .subject("Credit Alert!")
                    .templateName("credit-alert")
                    .templateVariables(rcvrVars)
                    .build();
            notificationService.sendEmail(notificationDTOForRcvrs, reciever);
        }
    }

}
