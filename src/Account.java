import java.math.BigDecimal;

/** Доступ к счёту для чтения. Все операции с деньгами выполняет Bank. */
public interface Account {
    int getId();
    BigDecimal getBalance();
}
