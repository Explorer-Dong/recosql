import java.sql.*;
@SuppressWarnings("all")
public class JdbcR40 {
    public static void main(String[] a) throws Exception {
        String url = "jdbc:monetdb://localhost:10021/demo?user=monetdb&password=monetdb";
        try (Connection c = DriverManager.getConnection("jdbc:monetdb://localhost:10021/monetdb?user=monetdb&password=monetdb")) {
            run(c, "CREATE TABLE j40(c0 INT)");
            run(c, "INSERT INTO j40 VALUES (1),(2)");
            run(c, "CREATE VIEW jv40 AS SELECT '\\uD800' FROM j40");   // expect SQLException
            run(c, "SELECT count(*) FROM j40");                        // key probe: same connection
            run(c, "SELECT * FROM j40");
            run(c, "DROP TABLE j40");
        }
    }
    static void run(Connection c, String sql) {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            System.out.println("OK   : " + sql.substring(0, Math.min(60, sql.length())) + (r.next() ? " -> " + r.getString(1) : ""));
        } catch (Exception e) {
            System.out.println("ERROR: " + sql.substring(0, Math.min(60, sql.length())) + " => " + String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
        }
    }
}
