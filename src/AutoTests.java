import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Автоматические тесты граничных случаев, целостности журнала и отсутствия взаимных блокировок (deadlock).
 */
public class AutoTests {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== ЗАПУСК АВТОТЕСТОВ БАНКОВСКОЙ СИСТЕМЫ ===\n");

        runTest("1. Отрицательный, null и дробный (>2 знаков) начальный баланс", AutoTests::testInvalidInitialBalance);
        runTest("2. Пополнение и снятие: 0, отрицательная, null и scale > 2 сумма", AutoTests::testInvalidAmounts);
        runTest("3. Снятие суммы больше текущего баланса", AutoTests::testWithdrawExceedsBalance);
        runTest("4. Операции с несуществующим счётом", AutoTests::testNonExistentAccount);
        runTest("5. Перевод самому себе", AutoTests::testSelfTransfer);
        runTest("6. Целостность журнала транзакций, статусов и порядка seq", AutoTests::testJournalIntegrity);
        runTest("7. Стресс-тест на deadlock: по 100 000 переводов в каждую сторону", AutoTests::testNoDeadlock);
        runTest("8. Параллельная запись в память и файл", AutoTests::testParallelJournal);
        runTest("9. Одновременные переводы с одного счёта", AutoTests::testOverdraft);

        System.out.println("\n=============================================");
        System.out.printf("ИТОГО: пройдено %d, провалено %d%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testInvalidInitialBalance() {
        Bank bank = new Bank();

        expectThrows(IllegalArgumentException.class, () -> bank.createAccount(new BigDecimal("-0.01")),
                "Отрицательный баланс должен вызывать IllegalArgumentException");
        expectThrows(IllegalArgumentException.class, () -> bank.createAccount(null),
                "null-баланс должен вызывать IllegalArgumentException");
        expectThrows(IllegalArgumentException.class, () -> bank.createAccount(new BigDecimal("10.005")),
                "Баланс с 3 знаками после запятой должен вызывать IllegalArgumentException");

        Account zeroAcc = bank.createAccount(BigDecimal.ZERO);
        assertEquals(BigDecimal.ZERO, zeroAcc.getBalance(), "Счёт с нулевым балансом должен создаваться");
    }

    private static void testInvalidAmounts() {
        Bank bank = new Bank();
        Account acc = bank.createAccount(new BigDecimal("100.00"));
        int id = acc.getId();

        BigDecimal[] badAmounts = {
                null,
                BigDecimal.ZERO,
                new BigDecimal("-10.00"),
                new BigDecimal("10.005")
        };

        for (BigDecimal bad : badAmounts) {
            assertFalse(bank.deposit(id, bad), "Пополнение на " + bad + " должно быть отклонено");
            assertFalse(bank.withdraw(id, bad), "Снятие на " + bad + " должно быть отклонено");
        }
        assertEquals(new BigDecimal("100.00"), acc.getBalance(), "Баланс не должен измениться после некорректных операций");
    }

    private static void testWithdrawExceedsBalance() {
        Bank bank = new Bank();
        Account acc = bank.createAccount(new BigDecimal("50.00"));

        assertFalse(bank.withdraw(acc.getId(), new BigDecimal("50.01")),
                "Снятие сверх баланса должно возвращать false");
        assertEquals(new BigDecimal("50.00"), acc.getBalance(),
                "Баланс не должен измениться при отказе в снятии");
    }

    private static void testNonExistentAccount() {
        Bank bank = new Bank();
        Account acc = bank.createAccount(new BigDecimal("100.00"));
        int missingId = 999;

        assertFalse(bank.deposit(missingId, new BigDecimal("10.00")), "Пополнение несуществующего счёта -> false");
        assertFalse(bank.withdraw(missingId, new BigDecimal("10.00")), "Снятие с несуществующего счёта -> false");
        assertFalse(bank.transfer(missingId, acc.getId(), new BigDecimal("10.00")), "Перевод с несуществующего счёта -> false");
        assertFalse(bank.transfer(acc.getId(), missingId, new BigDecimal("10.00")), "Перевод на несуществующий счёт -> false");
        assertEquals(new BigDecimal("100.00"), acc.getBalance(), "Баланс существующего счёта не должен измениться");
    }

    private static void testSelfTransfer() {
        Bank bank = new Bank();
        Account acc = bank.createAccount(new BigDecimal("200.00"));

        assertFalse(bank.transfer(acc.getId(), acc.getId(), new BigDecimal("50.00")),
                "Перевод самому себе должен быть отклонён");
        assertEquals(new BigDecimal("200.00"), acc.getBalance(),
                "Баланс после попытки перевода самому себе должен остаться прежним");
    }

    private static void testJournalIntegrity() {
        Bank bank = new Bank();
        Account a = bank.createAccount(new BigDecimal("100.00")); // #1 CREATE SUCCESS
        Account b = bank.createAccount(new BigDecimal("50.00"));  // #2 CREATE SUCCESS

        bank.deposit(a.getId(), new BigDecimal("25.00"));         // #3 DEPOSIT SUCCESS
        bank.withdraw(b.getId(), new BigDecimal("100.00"));       // #4 WITHDRAW FAILED
        bank.transfer(a.getId(), b.getId(), new BigDecimal("40.00")); // #5 TRANSFER SUCCESS
        bank.transfer(a.getId(), a.getId(), new BigDecimal("10.00")); // #6 TRANSFER FAILED

        List<Transaction> log = bank.getTransactions();
        assertEquals(6, log.size(), "Ожидалось ровно 6 записей в журнале");

        assertTx(log.get(0), 1L, Transaction.Type.CREATE, Transaction.Status.SUCCESS);
        assertTx(log.get(1), 2L, Transaction.Type.CREATE, Transaction.Status.SUCCESS);
        assertTx(log.get(2), 3L, Transaction.Type.DEPOSIT, Transaction.Status.SUCCESS);
        assertTx(log.get(3), 4L, Transaction.Type.WITHDRAW, Transaction.Status.FAILED);
        assertTx(log.get(4), 5L, Transaction.Type.TRANSFER, Transaction.Status.SUCCESS);
        assertTx(log.get(5), 6L, Transaction.Type.TRANSFER, Transaction.Status.FAILED);
    }

    private static void testParallelJournal() throws Exception {
        Path file = Files.createTempFile("bank-test-", ".log");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            Bank bank = new Bank(file);
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(pool.submit(() -> {
                    Account account = bank.createAccount(BigDecimal.ZERO);
                    for (int n = 0; n < 100; n++) {
                        bank.deposit(account.getId(), BigDecimal.ONE);
                    }
                }));
            }
            for (Future<?> task : tasks) task.get(10, TimeUnit.SECONDS);
            List<Transaction> journal = bank.getTransactions();
            List<String> lines = Files.readAllLines(file);
            assertEquals(808, journal.size(), "Число записей в памяти");
            assertEquals(journal.size(), lines.size(), "Число строк в файле");
            for (int i = 0; i < journal.size(); i++) {
                assertEquals(i + 1L, journal.get(i).getSeq(), "Нарушена нумерация");
                assertEquals(journal.get(i).toString(), lines.get(i), "Расхождение в строке " + (i + 1));
            }
            assertEquals(BigDecimal.valueOf(800), bank.getTotalBalance(), "Сумма пополнений");
        } finally {
            pool.shutdownNow();
            Files.deleteIfExists(file);
        }
    }

    private static void testOverdraft() throws Exception {
        Bank bank = new Bank();
        Account source = bank.createAccount(BigDecimal.TEN);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                Account target = bank.createAccount(BigDecimal.ZERO);
                results.add(pool.submit(() -> bank.transfer(source.getId(), target.getId(), BigDecimal.ONE)));
            }
            int successes = 0;
            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) successes++;
            }
            assertEquals(10, successes, "Число успешных переводов");
            assertEquals(BigDecimal.ZERO, source.getBalance(), "Остаток отправителя");
            assertEquals(BigDecimal.TEN, bank.getTotalBalance(), "Общая сумма");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testNoDeadlock() throws Exception {
        Bank bank = new Bank();
        Account a = bank.createAccount(new BigDecimal("1000000.00"));
        Account b = bank.createAccount(new BigDecimal("1000000.00"));
        BigDecimal initialTotal = bank.getTotalBalance();
        int iterations = 100_000;

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> taskAtoB = () -> {
                for (int i = 0; i < iterations; i++) {
                    bank.transfer(a.getId(), b.getId(), BigDecimal.ONE);
                }
                return null;
            };
            Callable<Void> taskBtoA = () -> {
                for (int i = 0; i < iterations; i++) {
                    bank.transfer(b.getId(), a.getId(), BigDecimal.ONE);
                }
                return null;
            };

            Future<Void> f1 = pool.submit(taskAtoB);
            Future<Void> f2 = pool.submit(taskBtoA);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            f1.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            f2.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertEquals(2 + iterations * 2, bank.getTransactions().size(), "Число записей");
            assertEquals(new BigDecimal("1000000.00"), a.getBalance(), "Баланс первого счёта");

            assertEquals(initialTotal, bank.getTotalBalance(),
                    "Общая сумма после 200 000 встречных переводов обязана сохраниться");
        } finally {
            pool.shutdownNow();
        }
    }

    // --- Вспомогательные методы проверок ---

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void runTest(String name, ThrowingRunnable test) {
        try {
            test.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t.getMessage());
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + " (ожидалось: " + expected + ", получено: " + actual + ")");
        }
    }

    private static void assertEquals(BigDecimal expected, BigDecimal actual, String message) {
        if (expected.compareTo(actual) != 0) {
            throw new AssertionError(message + " (ожидалось: " + expected + ", получено: " + actual + ")");
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertTx(Transaction tx, long expectedSeq,
                                 Transaction.Type expectedType, Transaction.Status expectedStatus) {
        assertEquals(expectedSeq, tx.getSeq(), "Неверный порядковый номер seq");
        assertEquals(expectedType, tx.getType(), "Неверный тип операции #" + expectedSeq);
        assertEquals(expectedStatus, tx.getStatus(), "Неверный статус операции #" + expectedSeq);
    }

    private static void expectThrows(Class<? extends Throwable> expectedType,
                                     ThrowingRunnable action, String message) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expectedType.isInstance(t)) {
                return;
            }
            throw new AssertionError(message + " (выброшено " + t.getClass().getSimpleName() + ")");
        }
        throw new AssertionError(message + " (исключение не было выброшено)");
    }
}