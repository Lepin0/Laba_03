import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Потокобезопасная модель банка: управление счетами, выполнение операций и ведение журнала транзакций.
 * <p>
 * Синхронизация построена на тонкой блокировке (per-account {@link java.util.concurrent.locks.ReentrantLock})
 * с глобальным порядком захвата замков по возрастанию {@code accountId}, что полностью исключает
 * взаимную блокировку (deadlock) при встречных переводах.
 */
public class Bank {
    private static final class BankAccount implements Account {
        private final int id;
        private final ReentrantLock lock = new ReentrantLock();
        private BigDecimal balance;

        BankAccount(int id, BigDecimal balance) {
            this.id = id;
            this.balance = balance;
        }

        @Override
        public int getId() {
            return id;
        }

        @Override
        public BigDecimal getBalance() {
            lock.lock();
            try {
                return balance;
            } finally {
                lock.unlock();
            }
        }
    }

    private final Map<Integer, BankAccount> accounts = new ConcurrentHashMap<>();
    private int nextId = 1;
    private final List<Transaction> transactions = new ArrayList<>();
    private final Path logFilePath;
    private volatile boolean fileError;

    /**
     * Создаёт экземпляр банка с хранением журнала транзакций только в оперативной памяти.
     */
    public Bank() {
        this(null);
    }

    /**
     * Создаёт экземпляр банка с дублированием журнала транзакций в файл.
     * При инициализации существующий файл очищается и создаётся заново.
     *
     * @param logFilePath путь к файлу журнала (например, {@code Path.of("journal.log")})
     *                    или {@code null} для отключения файлового логирования
     */
    public Bank(Path logFilePath) {
        this.logFilePath = logFilePath;
        if (logFilePath != null) {
            try {
                Files.writeString(logFilePath, "", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                fileError = true;
                System.err.println("Не удалось инициализировать файл журнала: " + e.getMessage());
            }
        }
    }

    /**
     * Создаёт новый счёт с заданным начальным балансом и фиксирует операцию в журнале.
     *
     * @param initialBalance начальный баланс (не {@code null}, не отрицательный, не более 2 знаков после запятой)
     * @return созданный счёт {@link Account}
     * @throws IllegalArgumentException если начальный баланс отрицательный, {@code null} или имеет {@code scale > 2}
     */
    public synchronized Account createAccount(BigDecimal initialBalance) {
        if (initialBalance == null || initialBalance.compareTo(BigDecimal.ZERO) < 0 || initialBalance.scale() > 2) {
            throw new IllegalArgumentException("Некорректный начальный баланс: " + initialBalance);
        }
        int id = nextId++;
        BankAccount account = new BankAccount(id, initialBalance);
        log(Transaction.Type.CREATE, null, id, initialBalance, Transaction.Status.SUCCESS, "Счёт создан");
        accounts.put(id, account);
        return account;
    }

    /**
     * Возвращает счёт для чтения по идентификатору.
     *
     * @param id идентификатор счёта
     * @return объект {@link Account} или {@code null}, если счёт не найден
     */
    public Account getAccount(int id) {
        return accounts.get(id);
    }

    /**
     * Возвращает текущий баланс счёта по его идентификатору.
     *
     * @param id идентификатор счёта
     * @return баланс счёта или {@code null}, если счёт не существует
     */
    public BigDecimal getBalance(int id) {
        BankAccount acc = accounts.get(id);
        return acc != null ? acc.getBalance() : null;
    }

    /**
     * Возвращает неизменяемую коллекцию всех открытых счетов.
     *
     * @return коллекция счетов
     */
    public Collection<Account> getAllAccounts() {
        return Collections.unmodifiableCollection(accounts.values());
    }

    /**
     * Пополняет указанный счёт на сумму {@code amount}.
     * <p>
     * Возвращает {@code false} и записывает транзакцию со статусом {@link Transaction.Status#FAILED}, если:
     * <ul>
     *   <li>счёт с идентификатором {@code accountId} не найден (причина: {@code "Счёт не найден"});</li>
     *   <li>сумма {@code amount == null}, {@code <= 0} или имеет более 2 знаков после запятой
     *       (причина: {@code "Некорректная сумма"}).</li>
     * </ul>
     * При успехе баланс увеличивается на {@code amount}, в журнал пишется {@link Transaction.Status#SUCCESS}
     * ({@code "Пополнено"}) и возвращается {@code true}.
     *
     * @param accountId идентификатор пополняемого счёта
     * @param amount    сумма пополнения
     * @return {@code true}, если пополнение выполнено; {@code false}, если операция отклонена
     */
    public boolean deposit(int accountId, BigDecimal amount) {
        BankAccount acc = accounts.get(accountId);
        if (acc == null) {
            log(Transaction.Type.DEPOSIT, null, accountId, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }
        if (!isValidAmount(amount)) {
            log(Transaction.Type.DEPOSIT, null, accountId, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }
        // Запись в журнал под замком счёта: порядок записей совпадает с порядком изменений баланса
        acc.lock.lock();
        try {
            acc.balance = acc.balance.add(amount);
            log(Transaction.Type.DEPOSIT, null, accountId, amount, Transaction.Status.SUCCESS, "Пополнено");
            return true;
        } finally {
            acc.lock.unlock();
        }
    }

    /**
     * Списывает сумму {@code amount} с указанного счёта.
     * <p>
     * Возвращает {@code false} и записывает транзакцию со статусом {@link Transaction.Status#FAILED}
     * (баланс счёта при этом не изменяется), если:
     * <ul>
     *   <li>счёт с идентификатором {@code accountId} не найден (причина: {@code "Счёт не найден"});</li>
     *   <li>сумма {@code amount == null}, {@code <= 0} или имеет более 2 знаков после запятой
     *       (причина: {@code "Некорректная сумма"});</li>
     *   <li>текущий баланс счёта меньше {@code amount} (причина: {@code "Недостаточно средств"}).</li>
     * </ul>
     * При успехе баланс уменьшается на {@code amount}, в журнал пишется {@link Transaction.Status#SUCCESS}
     * ({@code "Снято"}) и возвращается {@code true}.
     *
     * @param accountId идентификатор счёта списания
     * @param amount    сумма снятия
     * @return {@code true}, если средства списаны; {@code false}, если операция отклонена
     */
    public boolean withdraw(int accountId, BigDecimal amount) {
        BankAccount acc = accounts.get(accountId);
        if (acc == null) {
            log(Transaction.Type.WITHDRAW, accountId, null, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }
        if (!isValidAmount(amount)) {
            log(Transaction.Type.WITHDRAW, accountId, null, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }
        acc.lock.lock();
        try {
            boolean ok = acc.balance.compareTo(amount) >= 0;
            if (ok) {
                acc.balance = acc.balance.subtract(amount);
            }
            log(Transaction.Type.WITHDRAW, accountId, null, amount,
                    ok ? Transaction.Status.SUCCESS : Transaction.Status.FAILED,
                    ok ? "Снято" : "Недостаточно средств");
            return ok;
        } finally {
            acc.lock.unlock();
        }
    }

    /**
     * Выполняет атомарный перевод суммы {@code amount} со счёта {@code fromId} на счёт {@code toId}.
     * <p>
     * Для предотвращения взаимной блокировки (deadlock) замки обоих счетов всегда захватываются
     * в строгом порядке возрастания их идентификаторов ({@code min(fromId, toId)}, затем {@code max(fromId, toId)}).
     * <p>
     * Возвращает {@code false} и записывает транзакцию со статусом {@link Transaction.Status#FAILED}
     * (балансы обоих счетов остаются неизменными), если:
     * <ul>
     *   <li>{@code fromId == toId} (причина: {@code "Тот же самый счёт"});</li>
     *   <li>сумма {@code amount == null}, {@code <= 0} или имеет более 2 знаков после запятой
     *       (причина: {@code "Некорректная сумма"});</li>
     *   <li>один или оба счёта не существуют (причина: {@code "Счёт не найден"});</li>
     *   <li>на счёте отправителя недостаточно средств (причина: {@code "Недостаточно средств"}).</li>
     * </ul>
     * При успехе средства списываются с {@code fromId} и зачисляются на {@code toId},
     * в журнал пишется {@link Transaction.Status#SUCCESS} ({@code "Перевод выполнен"}) и возвращается {@code true}.
     *
     * @param fromId идентификатор счёта отправителя
     * @param toId   идентификатор счёта получателя
     * @param amount сумма перевода
     * @return {@code true}, если перевод выполнен; {@code false}, если операция отклонена
     */
    public boolean transfer(int fromId, int toId, BigDecimal amount) {
        if (fromId == toId) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Тот же самый счёт");
            return false;
        }
        if (!isValidAmount(amount)) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Некорректная сумма");
            return false;
        }

        BankAccount from = accounts.get(fromId);
        BankAccount to = accounts.get(toId);
        if (from == null || to == null) {
            log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Счёт не найден");
            return false;
        }

        // Строгий порядок блокировки по ID исключает взаимную блокировку (Deadlock)
        BankAccount firstLock = from.getId() < to.getId() ? from : to;
        BankAccount secondLock = from.getId() < to.getId() ? to : from;

        firstLock.lock.lock();
        try {
            secondLock.lock.lock();
            try {
                if (from.balance.compareTo(amount) < 0) {
                    log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.FAILED, "Недостаточно средств");
                    return false;
                }
                BigDecimal credited = to.balance.add(amount);
                from.balance = from.balance.subtract(amount);
                to.balance = credited;
                log(Transaction.Type.TRANSFER, fromId, toId, amount, Transaction.Status.SUCCESS, "Перевод выполнен");
                return true;
            } finally {
                secondLock.lock.unlock();
            }
        } finally {
            firstLock.lock.unlock();
        }
    }

    /**
     * Вычисляет согласованную общую сумму средств на всех счетах банка.
     * <p>
     * Последовательно захватывает замки всех счетов в порядке возрастания их ID,
     * формируя атомарный снимок состояния банка без остановки рабочих потоков.
     *
     * @return суммарный баланс всех счетов
     */
    public synchronized BigDecimal getTotalBalance() {
        // Пока собираем снимок, createAccount не может добавить новый счёт.
        List<BankAccount> sorted = new ArrayList<>(accounts.values());
        sorted.sort(Comparator.comparingInt(Account::getId));
        int locked = 0;
        try {
            for (BankAccount a : sorted) {
                a.lock.lock();
                locked++;
            }
            BigDecimal total = BigDecimal.ZERO;
            for (BankAccount a : sorted) {
                total = total.add(a.balance);
            }
            return total;
        } finally {
            for (int i = locked - 1; i >= 0; i--) {
                sorted.get(i).lock.unlock();
            }
        }
    }

    /**
     * Возвращает копию журнала транзакций (изменение возвращённого списка не затрагивает внутренний журнал).
     *
     * @return список всех зафиксированных транзакций
     */
    public List<Transaction> getTransactions() {
        synchronized (transactions) {
            return new ArrayList<>(transactions);
        }
    }

    public boolean hasFileError() {
        return fileError;
    }

    private boolean isValidAmount(BigDecimal amount) {
        return amount != null && amount.compareTo(BigDecimal.ZERO) > 0 && amount.scale() <= 2;
    }

    private void log(Transaction.Type type, Integer fromId, Integer toId, BigDecimal amount,
                     Transaction.Status status, String reason) {
        // Нумерация и запись в оба журнала должны идти в одном порядке.
        synchronized (transactions) {
            long seq = transactions.size() + 1L;
            Transaction tx = new Transaction(seq, type, fromId, toId, amount, status, reason);
            transactions.add(tx);
            if (logFilePath != null && !fileError) {
                try {
                    Files.writeString(logFilePath, tx + System.lineSeparator(),
                            StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                } catch (IOException e) {
                    fileError = true;
                    System.err.println("Ошибка записи, журнал продолжен в памяти: " + e.getMessage());
                }
            }
        }
    }
}
