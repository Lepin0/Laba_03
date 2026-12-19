import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Точка входа: демонстрация работы банковской системы, многопоточный стресс-тест,
 * бенчмарк стратегий блокировки и интерактивное консольное меню.
 */
public class Main {
    private static final int ACCOUNT_COUNT = 6;
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000.00");
    private static final int THREAD_COUNT = 8;
    private static final int PHASE1_OPERATIONS = 6000;  // только переводы
    private static final int PHASE2_OPERATIONS = 6000;  // переводы + пополнения + снятия

    /** Потокобезопасные счётчики результатов операций. */
    private static final class Stats {
        final LongAdder transferOk = new LongAdder();
        final LongAdder transferFailed = new LongAdder();
        final LongAdder depositOk = new LongAdder();
        final LongAdder depositFailed = new LongAdder();
        final LongAdder withdrawOk = new LongAdder();
        final LongAdder withdrawFailed = new LongAdder();
        final LongAdder depositedCents = new LongAdder();
        final LongAdder withdrawnCents = new LongAdder();
    }

    public static void main(String[] args) throws InterruptedException {
        if (args.length > 0 && "--menu".equalsIgnoreCase(args[0])) {
            try (Scanner scanner = new Scanner(System.in)) {
                runInteractiveMenu(new Bank(Path.of("journal.log")), scanner);
            }
            return;
        }

        Bank bank = new Bank(Path.of("journal.log"));
        for (int i = 0; i < ACCOUNT_COUNT; i++) {
            bank.createAccount(INITIAL_BALANCE);
        }

        BigDecimal totalStart = bank.getTotalBalance();
        System.out.println("=== ЗАПУСК СТРЕСС-ТЕСТА БАНКОВСКОЙ СИСТЕМЫ ===");
        System.out.printf("Счетов: %d | Потоков: %d%n", ACCOUNT_COUNT, THREAD_COUNT);
        System.out.println("Общая сумма в начале: " + totalStart);

        // ---------- Этап 1: только переводы, сумма обязана оставаться постоянной ----------
        System.out.println("\n--- ЭТАП 1: " + PHASE1_OPERATIONS + " переводов + параллельный аудитор суммы ---");
        Stats phase1 = new Stats();
        LongAdder auditChecks = new LongAdder();
        LongAdder auditErrors = new LongAdder();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread auditor = new Thread(() -> {
            while (running.get()) {
                BigDecimal snapshot = bank.getTotalBalance();
                auditChecks.increment();
                if (snapshot.compareTo(totalStart) != 0) {
                    auditErrors.increment();
                }
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "auditor");
        auditor.setDaemon(true);
        auditor.start();

        long time1;
        try {
            time1 = runWorkload(bank, PHASE1_OPERATIONS, false, phase1);
        } finally {
            running.set(false);
            auditor.interrupt();
            auditor.join();
        }

        BigDecimal totalAfter1 = bank.getTotalBalance();
        System.out.println("Время выполнения:   " + time1 + " мс");
        System.out.println("Переводов: успешно " + phase1.transferOk.sum()
                + " | отклонено " + phase1.transferFailed.sum());
        System.out.println("Сумма после этапа:  " + totalAfter1);
        System.out.println("Аудит во время переводов: проверок " + auditChecks.sum()
                + ", расхождений " + auditErrors.sum());
        boolean phase1Ok = totalAfter1.compareTo(totalStart) == 0 && auditErrors.sum() == 0;
        System.out.println("Контроль суммы:     " + (phase1Ok ? "OK" : "ОШИБКА"));

        // ---------- Этап 2: переводы, пополнения и снятия ----------
        System.out.println("\n--- ЭТАП 2: " + PHASE2_OPERATIONS + " смешанных операций (80% переводы, 10% пополнения, 10% снятия) ---");
        Stats phase2 = new Stats();
        long time2 = runWorkload(bank, PHASE2_OPERATIONS, true, phase2);

        BigDecimal deposited = BigDecimal.valueOf(phase2.depositedCents.sum(), 2);
        BigDecimal withdrawn = BigDecimal.valueOf(phase2.withdrawnCents.sum(), 2);
        BigDecimal expected = totalAfter1.add(deposited).subtract(withdrawn);
        BigDecimal totalAfter2 = bank.getTotalBalance();
        boolean phase2Ok = expected.compareTo(totalAfter2) == 0;

        System.out.println("Время выполнения:   " + time2 + " мс");
        System.out.println("Переводы:    успешно " + phase2.transferOk.sum() + " | отклонено " + phase2.transferFailed.sum());
        System.out.println("Пополнения:  успешно " + phase2.depositOk.sum() + " | отклонено " + phase2.depositFailed.sum());
        System.out.println("Снятия:      успешно " + phase2.withdrawOk.sum() + " | отклонено " + phase2.withdrawFailed.sum());
        System.out.println("Пополнено всего: " + deposited + " | Снято всего: " + withdrawn);
        System.out.println("Ожидаемая сумма (было + пополнено - снято): " + expected);
        System.out.println("Фактическая сумма:                          " + totalAfter2);
        System.out.println("Контроль суммы:     " + (phase2Ok ? "OK" : "ОШИБКА"));

        // ---------- Итоговые проверки ----------
        boolean hasNegativeBalance = bank.getAllAccounts().stream()
                .anyMatch(acc -> acc.getBalance().compareTo(BigDecimal.ZERO) < 0);
        boolean journalOk = verifyJournal(bank);

        printBalanceChart(bank);
        System.out.println("\n--- ИТОГОВЫЕ ПРОВЕРКИ ---");
        System.out.println("Этап 1, сумма сохранена:       " + (phase1Ok ? "OK" : "ОШИБКА"));
        System.out.println("Этап 2, сумма сходится:        " + (phase2Ok ? "OK" : "ОШИБКА"));
        System.out.println("Отрицательных балансов нет:    " + (!hasNegativeBalance ? "OK" : "ОШИБКА (есть баланс < 0)"));
        System.out.println("Журнал согласован с балансами: " + (journalOk ? "OK" : "ОШИБКА"));
        System.out.println("Записей в журнале: " + bank.getTransactions().size()
                + (bank.hasFileError() ? " (ошибка записи в файл)" : " (сохранено в journal.log)"));

        printRecentTransactions(bank, 10);

        // ---------- Бенчмарк стратегий блокировки ----------
        runLockBenchmark();

        // ---------- Предложение перейти в интерактивное меню ----------
        try (Scanner scanner = new Scanner(System.in)) {
            System.out.print("\nОткрыть интерактивное меню для ручной проверки? (y/n): ");
            if (scanner.hasNextLine() && scanner.nextLine().trim().equalsIgnoreCase("y")) {
                runInteractiveMenu(bank, scanner);
            }
        }
    }

    /**
     * Запускает операции в пуле потоков и ждёт завершения.
     *
     * @param mixed false: только переводы; true: 80% переводов, 10% пополнений, 10% снятий
     * @return время выполнения в миллисекундах
     */
    private static long runWorkload(Bank bank, int totalOps, boolean mixed, Stats stats) {
        ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
        List<Callable<Void>> tasks = new ArrayList<>();

        for (int t = 0; t < THREAD_COUNT; t++) {
            int opsForThread = totalOps / THREAD_COUNT + (t < totalOps % THREAD_COUNT ? 1 : 0);
            tasks.add(() -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < opsForThread; i++) {
                    int cents = rnd.nextInt(100, 35001); // от 1.00 до 350.00
                    BigDecimal amount = BigDecimal.valueOf(cents, 2);
                    int choice = mixed ? rnd.nextInt(100) : 0;

                    if (choice < 80) {
                        int fromId = rnd.nextInt(1, ACCOUNT_COUNT + 1);
                        int toId;
                        do {
                            toId = rnd.nextInt(1, ACCOUNT_COUNT + 1);
                        } while (toId == fromId);
                        if (bank.transfer(fromId, toId, amount)) stats.transferOk.increment();
                        else stats.transferFailed.increment();
                    } else if (choice < 90) {
                        int id = rnd.nextInt(1, ACCOUNT_COUNT + 1);
                        if (bank.deposit(id, amount)) {
                            stats.depositOk.increment();
                            stats.depositedCents.add(cents);
                        } else {
                            stats.depositFailed.increment();
                        }
                    } else {
                        int id = rnd.nextInt(1, ACCOUNT_COUNT + 1);
                        if (bank.withdraw(id, amount)) {
                            stats.withdrawOk.increment();
                            stats.withdrawnCents.add(cents);
                        } else {
                            stats.withdrawFailed.increment();
                        }
                    }
                }
                return null;
            });
        }

        long start = System.currentTimeMillis();
        try {
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> future : futures) {
                future.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Выполнение прервано", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Ошибка в рабочем потоке", e.getCause());
        } finally {
            pool.shutdown();
        }
        return System.currentTimeMillis() - start;
    }

    /**
     * Сравнивает производительность тонкой блокировки (замок на каждый счёт в {@link Bank})
     * и грубой блокировки (один общий монитор {@code synchronized} на все операции банка)
     * при 100 000 параллельных переводах между 20 счетами в 8 потоках.
     */
    private static void runLockBenchmark() {
        final int benchAccounts = 20;
        final int benchThreads = 8;
        final int benchOps = 100_000;

        benchmarkTransfers(benchThreads, 10_000, benchAccounts, false);
        benchmarkTransfers(benchThreads, 10_000, benchAccounts, true);
        long fineMs = benchmarkTransfers(benchThreads, benchOps, benchAccounts, false);
        long coarseMs = benchmarkTransfers(benchThreads, benchOps, benchAccounts, true);

        System.out.println("\n--- БЕНЧМАРК СТРАТЕГИЙ БЛОКИРОВКИ (100 000 переводов, 20 счетов, 8 потоков) ---");
        System.out.println("Тонкая блокировка (per-account ReentrantLock): " + fineMs + " мс");
        System.out.println("Те же замки плюс глобальный synchronized:    " + coarseMs + " мс");
    }

    private static long benchmarkTransfers(int threads, int totalOps, int accCount, boolean global) {
        Bank bank = new Bank();
        for (int i = 0; i < accCount; i++) {
            bank.createAccount(new BigDecimal("10000.00"));
        }
        Object globalLock = new Object();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int ops = totalOps / threads + (t < totalOps % threads ? 1 : 0);
            tasks.add(() -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < ops; i++) {
                    int from = rnd.nextInt(1, accCount + 1);
                    int to = rnd.nextInt(1, accCount);
                    if (to >= from) to++;
                    if (global) {
                        synchronized (globalLock) {
                            bank.transfer(from, to, BigDecimal.ONE);
                        }
                    } else {
                        bank.transfer(from, to, BigDecimal.ONE);
                    }
                }
                return null;
            });
        }
        long start = System.currentTimeMillis();
        try {
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Бенчмарк прерван", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Ошибка бенчмарка", e.getCause());
        } finally {
            pool.shutdown();
        }
        return System.currentTimeMillis() - start;
    }

    /** Интерактивное консольное меню для демонстрации ручных операций. */
    private static void runInteractiveMenu(Bank bank, Scanner scanner) {
        while (true) {
            System.out.println("\n=== МЕНЮ БАНКА ===");
            System.out.println("1. Создать счёт");
            System.out.println("2. Пополнить счёт");
            System.out.println("3. Снять средства");
            System.out.println("4. Перевести между счетами");
            System.out.println("5. Показать балансы всех счетов");
            System.out.println("6. Показать последние 10 записей журнала");
            System.out.println("0. Выход");
            System.out.print("Выберите действие: ");

            try {
                String choice = scanner.nextLine().trim();
                switch (choice) {
                    case "1" -> {
                        System.out.print("Начальный баланс: ");
                        BigDecimal init = new BigDecimal(scanner.nextLine().trim());
                        Account created = bank.createAccount(init);
                        System.out.println("Создан счёт #" + created.getId() + " с балансом " + created.getBalance());
                    }
                    case "2" -> {
                        System.out.print("ID счёта: ");
                        int id = Integer.parseInt(scanner.nextLine().trim());
                        System.out.print("Сумма пополнения: ");
                        BigDecimal amt = new BigDecimal(scanner.nextLine().trim());
                        System.out.println(bank.deposit(id, amt) ? "Успешно пополнено." : "Операция отклонена (см. журнал).");
                    }
                    case "3" -> {
                        System.out.print("ID счёта: ");
                        int id = Integer.parseInt(scanner.nextLine().trim());
                        System.out.print("Сумма снятия: ");
                        BigDecimal amt = new BigDecimal(scanner.nextLine().trim());
                        System.out.println(bank.withdraw(id, amt) ? "Средства сняты." : "Операция отклонена (см. журнал).");
                    }
                    case "4" -> {
                        System.out.print("ID счёта отправителя: ");
                        int from = Integer.parseInt(scanner.nextLine().trim());
                        System.out.print("ID счёта получателя: ");
                        int to = Integer.parseInt(scanner.nextLine().trim());
                        System.out.print("Сумма перевода: ");
                        BigDecimal amt = new BigDecimal(scanner.nextLine().trim());
                        System.out.println(bank.transfer(from, to, amt) ? "Перевод выполнен." : "Операция отклонена (см. журнал).");
                    }
                    case "5" -> {
                        List<Account> sorted = new ArrayList<>(bank.getAllAccounts());
                        sorted.sort(Comparator.comparingInt(Account::getId));
                        for (Account a : sorted) {
                            System.out.printf("Счёт #%d: %s%n", a.getId(), a.getBalance());
                        }
                        System.out.println("Общая сумма в банке: " + bank.getTotalBalance());
                    }
                    case "6" -> printRecentTransactions(bank, 10);
                    case "0" -> {
                        System.out.println("Завершение работы.");
                        return;
                    }
                    default -> System.out.println("Неизвестная команда.");
                }
            } catch (java.util.NoSuchElementException e) {
                return;
            } catch (IllegalArgumentException e) {
                System.out.println("Ошибка ввода: " + e.getMessage());
            }
        }
    }

    /** Пересчитывает балансы по успешным записям журнала и сравнивает с реальными. */
    private static boolean verifyJournal(Bank bank) {
        Map<Integer, BigDecimal> replay = new HashMap<>();
        List<Transaction> journal = bank.getTransactions();
        if (journal.size() != ACCOUNT_COUNT + PHASE1_OPERATIONS + PHASE2_OPERATIONS) return false;
        long seq = 1;
        for (Transaction t : journal) {
            if (t.getSeq() != seq++) return false;
            if (t.getStatus() != Transaction.Status.SUCCESS) continue;
            if (t.getFromId() != null) replay.merge(t.getFromId(), t.getAmount().negate(), BigDecimal::add);
            if (t.getToId() != null) replay.merge(t.getToId(), t.getAmount(), BigDecimal::add);
        }
        boolean ok = true;
        for (Account acc : bank.getAllAccounts()) {
            BigDecimal fromJournal = replay.getOrDefault(acc.getId(), BigDecimal.ZERO);
            if (fromJournal.compareTo(acc.getBalance()) != 0) {
                System.out.println("Расхождение по счёту #" + acc.getId()
                        + ": журнал " + fromJournal + ", баланс " + acc.getBalance());
                ok = false;
            }
        }
        return ok;
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    private static void printBalanceChart(Bank bank) {
        List<Account> sorted = new ArrayList<>(bank.getAllAccounts());
        sorted.sort(Comparator.comparingInt(Account::getId));

        BigDecimal maxBalance = BigDecimal.ONE;
        for (Account acc : sorted) {
            if (acc.getBalance().compareTo(maxBalance) > 0) {
                maxBalance = acc.getBalance();
            }
        }

        System.out.println("\n--- БАЛАНСЫ СЧЕТОВ ПОСЛЕ СТРЕСС-ТЕСТА ---");
        System.out.printf("%-6s | %-11s | %-11s | %-22s%n",
                "Счёт", "Было", "Стало", "Шкала баланса");
        System.out.println("-------+-------------+-------------+-----------------------");

        int barWidth = 20;
        for (Account acc : sorted) {
            BigDecimal after = acc.getBalance();
            int filled = after.compareTo(BigDecimal.ZERO) <= 0
                    ? 0
                    : after.multiply(BigDecimal.valueOf(barWidth))
                    .divide(maxBalance, 0, RoundingMode.HALF_UP)
                    .intValue();
            filled = Math.min(barWidth, Math.max(0, filled));

            String bar = repeat("█", filled) + repeat("░", barWidth - filled);
            System.out.printf("#%-5d | %11s | %11s | [%s]%n",
                    acc.getId(), INITIAL_BALANCE, after, bar);
        }
    }

    private static void printRecentTransactions(Bank bank, int limit) {
        List<Transaction> all = bank.getTransactions();
        int start = Math.max(0, all.size() - limit);
        System.out.println("\n--- ПОСЛЕДНИЕ " + Math.min(limit, all.size()) + " ЗАПИСЕЙ ИЗ ЖУРНАЛА ---");
        for (int i = start; i < all.size(); i++) {
            System.out.println(all.get(i));
        }
    }
}