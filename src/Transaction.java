import java.math.BigDecimal;
import java.time.LocalDateTime;

/** Запись журнала: одна операция над счетами (успешная или отклонённая). */
public class Transaction {
    /** Тип операции. */
    public enum Type {
        CREATE, DEPOSIT, WITHDRAW, TRANSFER
    }

    /** Результат операции. */
    public enum Status {
        SUCCESS,
        FAILED
    }

    private final LocalDateTime timestamp;
    private final Type type;
    private final Integer fromId;
    private final Integer toId;
    private final BigDecimal amount;
    private final Status status;
    private final String reason;

    public Transaction(Type type, Integer fromId, Integer toId, BigDecimal amount, Status status, String reason) {
        this.timestamp = LocalDateTime.now();
        this.type = type;
        this.fromId = fromId;
        this.toId = toId;
        this.amount = amount;
        this.status = status;
        this.reason = reason;
    }

    public LocalDateTime getTimestamp() { return timestamp; }
    public Type getType() { return type; }

    /** Счёт-источник или {@code null} (создание, пополнение). */
    public Integer getFromId() { return fromId; }

    /** Счёт-получатель или {@code null} (снятие). */
    public Integer getToId() { return toId; }

    public BigDecimal getAmount() { return amount; }
    public Status getStatus() { return status; }
    public String getReason() { return reason; }

    @Override
    public String toString() {
        return String.format("[%s] %s | from=%s -> to=%s | amount=%s | %s (%s)",
                timestamp, type, fromId, toId, amount, status, reason);
    }
}