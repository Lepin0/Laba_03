import java.math.BigDecimal;
import java.util.concurrent.locks.ReentrantLock;

/** Банковский счёт. Все изменения баланса выполняются под замком счёта. */
public class Account {
    private final int id;
    private BigDecimal balance;
    private final ReentrantLock lock = new ReentrantLock();

    public Account(int id, BigDecimal initialBalance) {
        if (initialBalance == null || initialBalance.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Начальный баланс не может быть отрицательным");
        }
        this.id = id;
        this.balance = initialBalance;
    }

    public int getId() {
        return id;
    }

    /** Замок счёта; доступен только внутри пакета (для переводов и аудита в Bank). */
    ReentrantLock getLock() {
        return lock;
    }

    public BigDecimal getBalance() {
        lock.lock();
        try {
            return balance;
        } finally {
            lock.unlock();
        }
    }

    public boolean deposit(BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        lock.lock();
        try {
            balance = balance.add(amount);
            return true;
        } finally {
            lock.unlock();
        }
    }

    public boolean withdraw(BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        lock.lock();
        try {
            if (balance.compareTo(amount) < 0) {
                return false; // Недостаточно средств — баланс не трогаем
            }
            balance = balance.subtract(amount);
            return true;
        } finally {
            lock.unlock();
        }
    }

    // Вспомогательные методы для перевода под уже захваченными замками
    void rawWithdraw(BigDecimal amount) {
        balance = balance.subtract(amount);
    }

    void rawDeposit(BigDecimal amount) {
        balance = balance.add(amount);
    }
}