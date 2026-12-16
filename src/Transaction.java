import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Неизменяемая запись журнала транзакций: фиксирует любую попытку операции над счетами
 * (как успешную, так и отклонённую с указанием причины).
 */
public class Transaction {

    /** Тип банковской операции. */
    public enum Type {
        CREATE, DEPOSIT, WITHDRAW, TRANSFER
    }

    /** Итоговый статус операции. */
    public enum Status {
        SUCCESS,
        FAILED
    }

    private final long seq;
    private final LocalDateTime timestamp;
    private final Type type;
    private final Integer fromId;
    private final Integer toId;
    private final BigDecimal amount;
    private final Status status;
    private final String reason;

    /**
     * Создаёт запись журнала транзакций.
     *
     * @param seq    монотонно возрастающий порядковый номер записи в рамках банка
     * @param type   тип операции
     * @param fromId идентификатор счёта списания или {@code null} (для создания и пополнения)
     * @param toId   идентификатор счёта зачисления или {@code null} (для снятия)
     * @param amount сумма операции
     * @param status статус выполнения ({@link Status#SUCCESS} или {@link Status#FAILED})
     * @param reason текстовое пояснение результата или причины отказа
     */
    public Transaction(long seq, Type type, Integer fromId, Integer toId,
                       BigDecimal amount, Status status, String reason) {
        this.seq = seq;
        this.timestamp = LocalDateTime.now();
        this.type = type;
        this.fromId = fromId;
        this.toId = toId;
        this.amount = amount;
        this.status = status;
        this.reason = reason;
    }

    /** Возвращает порядковый номер транзакции. */
    public long getSeq() {
        return seq;
    }

    /** Возвращает момент времени создания записи. */
    public LocalDateTime getTimestamp() {
        return timestamp;
    }

    /** Возвращает тип операции. */
    public Type getType() {
        return type;
    }

    /** Возвращает счёт-источник или {@code null} (для {@link Type#CREATE} и {@link Type#DEPOSIT}). */
    public Integer getFromId() {
        return fromId;
    }

    /** Возвращает счёт-получатель или {@code null} (для {@link Type#WITHDRAW}). */
    public Integer getToId() {
        return toId;
    }

    /** Возвращает сумму операции. */
    public BigDecimal getAmount() {
        return amount;
    }

    /** Возвращает статус операции. */
    public Status getStatus() {
        return status;
    }

    /** Возвращает причину отказа или описание успешного выполнения. */
    public String getReason() {
        return reason;
    }

    @Override
    public String toString() {
        return String.format("#%d [%s] %s | from=%s -> to=%s | amount=%s | %s (%s)",
                seq, timestamp, type, fromId, toId, amount, status, reason);
    }
}