package com.finapp.finapp.transactions.services;

import com.finapp.finapp.account.entity.Account;
import com.finapp.finapp.account.repo.AccountRepo;
import com.finapp.finapp.auth_users.entity.User;
import com.finapp.finapp.auth_users.services.UserService;
import com.finapp.finapp.enums.AccountStatus;
import com.finapp.finapp.enums.TransactionType;
import com.finapp.finapp.exceptions.InsufficientBalanceException;
import com.finapp.finapp.exceptions.InvalidTransactionException;
import com.finapp.finapp.notification.dtos.NotificationDTO;
import com.finapp.finapp.notification.services.NotificationService;
import com.finapp.finapp.transactions.dtos.TransactionRequest;
import com.finapp.finapp.transactions.entity.Transaction;
import com.finapp.finapp.transactions.repo.TransactionRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.modelmapper.ModelMapper;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransactionServiceImplTest {

    @Mock TransactionRepo transactionRepo;
    @Mock AccountRepo accountRepo;
    @Mock UserService userService;
    @Mock NotificationService notificationService;
    @Mock ModelMapper modelMapper;

    @InjectMocks TransactionServiceImpl service;

    private User alice;
    private User bob;
    private Account aliceAccount;
    private Account bobAccount;

    @BeforeEach
    void setUp() {
        alice = User.builder().id(1L).firstName("Alice").email("alice@example.com").build();
        bob = User.builder().id(2L).firstName("Bob").email("bob@example.com").build();

        aliceAccount = account("2410000001", "500.00", alice, AccountStatus.ACTIVE);
        bobAccount = account("2420000002", "100.00", bob, AccountStatus.ACTIVE);

        lenient().when(userService.getCurrentLoggedInUser()).thenReturn(alice);
        lenient().when(accountRepo.findByAccountNumberForUpdate(aliceAccount.getAccountNumber()))
                .thenReturn(Optional.of(aliceAccount));
        lenient().when(accountRepo.findByAccountNumberForUpdate(bobAccount.getAccountNumber()))
                .thenReturn(Optional.of(bobAccount));
        lenient().when(accountRepo.findByAccountNumber(bobAccount.getAccountNumber()))
                .thenReturn(Optional.of(bobAccount));
        lenient().when(transactionRepo.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void cannotWithdrawFromSomeoneElsesAccount() {
        TransactionRequest req = request(TransactionType.WITHDRAWAL, "50.00", bobAccount.getAccountNumber(), null);

        assertThatThrownBy(() -> service.createTransaction(req))
                .isInstanceOf(AccessDeniedException.class);

        assertThat(bobAccount.getBalance()).isEqualByComparingTo("100.00");
        verify(transactionRepo, never()).save(any());
    }

    @Test
    void cannotTransferOutOfSomeoneElsesAccount() {
        TransactionRequest req = request(TransactionType.TRANSFER, "50.00",
                bobAccount.getAccountNumber(), aliceAccount.getAccountNumber());

        assertThatThrownBy(() -> service.createTransaction(req))
                .isInstanceOf(AccessDeniedException.class);

        assertThat(bobAccount.getBalance()).isEqualByComparingTo("100.00");
        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("500.00");
    }

    @Test
    void transferMovesMoneyAndEmailsReceiverTheirOwnBalance() {
        TransactionRequest req = request(TransactionType.TRANSFER, "120.50",
                aliceAccount.getAccountNumber(), bobAccount.getAccountNumber());

        service.createTransaction(req);

        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("379.50");
        assertThat(bobAccount.getBalance()).isEqualByComparingTo("220.50");

        ArgumentCaptor<NotificationDTO> email = ArgumentCaptor.forClass(NotificationDTO.class);
        verify(notificationService, times(2)).sendEmail(email.capture(), any(User.class));
        NotificationDTO receiverEmail = email.getAllValues().get(1);

        assertThat(receiverEmail.getRecipient()).isEqualTo("bob@example.com");
        assertThat(receiverEmail.getTemplateVariables())
                .containsEntry("accountNumber", bobAccount.getAccountNumber())
                .containsEntry("balance", bobAccount.getBalance());
    }

    @Test
    void withdrawalLargerThanBalanceIsRejected() {
        TransactionRequest req = request(TransactionType.WITHDRAWAL, "500.01", aliceAccount.getAccountNumber(), null);

        assertThatThrownBy(() -> service.createTransaction(req))
                .isInstanceOf(InsufficientBalanceException.class);

        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("500.00");
    }

    @Test
    void zeroOrNegativeAmountsAreRejected() {
        for (String amount : List.of("0", "-25.00")) {
            TransactionRequest req = request(TransactionType.DEPOSIT, amount, aliceAccount.getAccountNumber(), null);

            assertThatThrownBy(() -> service.createTransaction(req))
                    .isInstanceOf(InvalidTransactionException.class);
        }
        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("500.00");
    }

    @Test
    void transferToTheSameAccountIsRejected() {
        TransactionRequest req = request(TransactionType.TRANSFER, "10.00",
                aliceAccount.getAccountNumber(), aliceAccount.getAccountNumber());

        assertThatThrownBy(() -> service.createTransaction(req))
                .isInstanceOf(InvalidTransactionException.class);
    }

    @Test
    void closedAccountsCannotSendOrReceive() {
        bobAccount.setAccountStatus(AccountStatus.CLOSED);
        TransactionRequest toClosed = request(TransactionType.TRANSFER, "10.00",
                aliceAccount.getAccountNumber(), bobAccount.getAccountNumber());
        assertThatThrownBy(() -> service.createTransaction(toClosed))
                .isInstanceOf(InvalidTransactionException.class);

        aliceAccount.setAccountStatus(AccountStatus.CLOSED);
        TransactionRequest fromClosed = request(TransactionType.WITHDRAWAL, "10.00",
                aliceAccount.getAccountNumber(), null);
        assertThatThrownBy(() -> service.createTransaction(fromClosed))
                .isInstanceOf(InvalidTransactionException.class);

        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("500.00");
        assertThat(bobAccount.getBalance()).isEqualByComparingTo("100.00");
    }

    @Test
    void balanceUpdatesUseTheRowLock() {
        service.createTransaction(request(TransactionType.DEPOSIT, "25.00", aliceAccount.getAccountNumber(), null));

        verify(accountRepo).findByAccountNumberForUpdate(eq(aliceAccount.getAccountNumber()));
        assertThat(aliceAccount.getBalance()).isEqualByComparingTo("525.00");
    }

    private static Account account(String number, String balance, User owner, AccountStatus status) {
        return Account.builder()
                .accountNumber(number)
                .balance(new BigDecimal(balance))
                .user(owner)
                .accountStatus(status)
                .build();
    }

    private static TransactionRequest request(TransactionType type, String amount, String from, String to) {
        TransactionRequest req = new TransactionRequest();
        req.setTransactionType(type);
        req.setAmount(new BigDecimal(amount));
        req.setAccountNumber(from);
        req.setDestinationAccountNumber(to);
        return req;
    }
}
