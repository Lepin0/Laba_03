import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Банк: счета, операции над ними и журнал транзакций. Потокобезопасен. */
public class Bank {
    private final Map<Integer, Account> accounts = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Transaction> transactions = new ConcurrentLinkedQueue<>();
    private final AtomicInteger idGenerator = new AtomicInteger(1);

    public Account createAccount(BigDecimal initialBalance) {
        int id = idGenerator.getAndIncrement();
        Account account = new Account(id, initialBalance);
        accounts.put(id, account);
        log(Transaction.Type.CREATE, null, id, initialBalance, Transaction.Status.SUCCESS, "Счёт создан");
        return account;
    }

    public Account getAccount(int id) {
        return accounts.get(id);
    }

    public Collection<Account> getAllAccounts() {
        return accounts.values();
    }

    public boolean deposit(int accountId, BigDecimal amount) {
        Account acc = accounts.get(accountId);
        if (acc == null) {
            log(Transaction.Type.DEPOSIT, null, accountId, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            log(Transaction.Type.DEPOSIT, null, accountId, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }
        // Запись в журнал под замком счёта: порядок записей совпадает с порядком изменений баланса
        acc.getLock().lock();
        try {
            boolean ok = acc.deposit(amount);
            log(Transaction.Type.DEPOSIT, null, accountId, amount,
                    ok ? Transaction.Status.SUCCESS : Transaction.Status.FAILED,
                    ok ? "Пополнено" : "Ошибка пополнения");
            return ok;
        } finally {
            acc.getLock().unlock();
        }
    }

    public boolean withdraw(int accountId, BigDecimal amount) {
        Account acc = accounts.get(accountId);
        if (acc == null) {
            log(Transaction.Type.WITHDRAW, accountId, null, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            log(Transaction.Type.WITHDRAW, accountId, null, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }
        acc.getLock().lock();
        try {
            boolean ok = acc.withdraw(amount);
            log(Transaction.Type.WITHDRAW, accountId, null, amount,
                    ok ? Transaction.Status.SUCCESS : Transaction.Status.FAILED,
                    ok ? "Снято" : "Недостаточно средств");
            return ok;
        } finally {
            acc.getLock().unlock();
        }
    }

    public boolean transfer(int fromId, int toId, BigDecimal amount) {
        if (fromId == toId) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Тот же самый счёт");
            return false;
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }

        Account from = accounts.get(fromId);
        Account to = accounts.get(toId);
        if (from == null || to == null) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }

        // Строгий порядок блокировки по ID исключает взаимную блокировку (Deadlock)
        Account firstLock = from.getId() < to.getId() ? from : to;
        Account secondLock = from.getId() < to.getId() ? to : from;

        firstLock.getLock().lock();
        try {
            secondLock.getLock().lock();
            try {
                if (from.getBalance().compareTo(amount) < 0) {
                    log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Недостаточно средств");
                    return false;
                }
                from.rawWithdraw(amount);
                to.rawDeposit(amount);
                log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.SUCCESS, "Перевод выполнен");
                return true;
            } finally {
                secondLock.getLock().unlock();
            }
        } finally {
            firstLock.getLock().unlock();
        }
    }

    /**
     * Общая сумма на всех счетах. Берёт замки всех счетов в порядке ID,
     * поэтому даёт согласованный снимок даже во время переводов.
     */
    public BigDecimal getTotalBalance() {
        List<Account> sorted = new ArrayList<>(accounts.values());
        sorted.sort(Comparator.comparingInt(Account::getId));
        int locked = 0;
        try {
            for (Account a : sorted) {
                a.getLock().lock();
                locked++;
            }
            BigDecimal total = BigDecimal.ZERO;
            for (Account a : sorted) {
                total = total.add(a.getBalance());
            }
            return total;
        } finally {
            for (int i = locked - 1; i >= 0; i--) {
                sorted.get(i).getLock().unlock();
            }
        }
    }

    /** Копия журнала транзакций (изменение копии не влияет на журнал). */
    public List<Transaction> getTransactions() {
        return new ArrayList<>(transactions);
    }

    private void log(Transaction.Type type, Integer fromId, Integer toId, BigDecimal amount,
                     Transaction.Status status, String reason) {
        transactions.add(new Transaction(type, fromId, toId, amount, status, reason));
    }
}