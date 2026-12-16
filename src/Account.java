import java.math.BigDecimal;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Банковский счёт.
 * <p>
 * Все операции изменения баланса имеют пакетный уровень доступа и вызываются только из {@link Bank}
 * под захваченным замком счёта, что исключает изменение баланса в обход журнала транзакций.
 */
public class Account {
    private final int id;
    private BigDecimal balance;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Создаёт новый банковский счёт с указанным идентификатором и начальным балансом.
     *
     * @param id             уникальный идентификатор счёта
     * @param initialBalance начальный баланс (не может быть {@code null} или отрицательным)
     * @throws IllegalArgumentException если {@code initialBalance == null} или меньше нуля
     */
    public Account(int id, BigDecimal initialBalance) {
        if (initialBalance == null || initialBalance.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Начальный баланс не может быть отрицательным");
        }
        this.id = id;
        this.balance = initialBalance;
    }

    /**
     * Возвращает уникальный идентификатор счёта.
     *
     * @return идентификатор счёта
     */
    public int getId() {
        return id;
    }

    /**
     * Возвращает замок счёта. Доступен только внутри пакета (для {@link Bank}).
     *
     * @return экземпляр {@link ReentrantLock} данного счёта
     */
    ReentrantLock getLock() {
        return lock;
    }

    /**
     * Потокобезопасно возвращает текущий баланс счёта.
     *
     * @return текущий баланс
     */
    public BigDecimal getBalance() {
        lock.lock();
        try {
            return balance;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Пополняет счёт на указанную сумму (пакетный метод, вызывается только из {@link Bank}).
     *
     * @param amount сумма пополнения
     * @return {@code true}, если операция выполнена; {@code false}, если сумма некорректна
     */
    boolean deposit(BigDecimal amount) {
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

    /**
     * Списывает средства со счёта при наличии достаточного остатка (пакетный метод).
     *
     * @param amount сумма списания
     * @return {@code true}, если средств достаточно и списание выполнено; {@code false} иначе
     */
    boolean withdraw(BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        lock.lock();
        try {
            if (balance.compareTo(amount) < 0) {
                return false;
            }
            balance = balance.subtract(amount);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Списание без повторного захвата замка (вызывается внутри {@link Bank#transfer} под обоими замками). */
    void rawWithdraw(BigDecimal amount) {
        balance = balance.subtract(amount);
    }

    /** Зачисление без повторного захвата замка (вызывается внутри {@link Bank#transfer} под обоими замками). */
    void rawDeposit(BigDecimal amount) {
        balance = balance.add(amount);
    }
}