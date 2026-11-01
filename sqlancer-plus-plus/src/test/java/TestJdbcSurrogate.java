import java.sql.*;
public class TestJdbcSurrogate {
    public static void main(String[] a) throws Exception {
        String url = "jdbc:monetdb://localhost:10021/monetdb";
        try (Connection c = DriverManager.getConnection(url, "monetdb", "monetdb")) {
            exec(c, "DROP VIEW IF EXISTS vj40 CASCADE");
            exec(c, "DROP TABLE IF EXISTS tj40");
            exec(c, "CREATE TABLE tj40(c0 INT)");
            exec(c, "INSERT INTO tj40 VALUES (1),(2)");
            System.out.println("before: " + query(c, "SELECT COUNT(*) FROM tj40"));
            // unpaired surrogate, exactly as the fuzzer emitted it
            exec(c, "CREATE VIEW vj40 AS SELECT (('" + String.valueOf('\uD800') + "')||('x')) AS s FROM tj40");
            try {
                System.out.println("after-fail same-conn: " + query(c, "SELECT COUNT(*) FROM tj40"));
            } catch (SQLException e) {
                System.out.println("after-fail same-conn BROKEN: " + firstLine(e.getMessage()));
            }
            // control: unrelated syntax error then same-conn select
            exec(c, "SELECT 'a' +");
            try {
                System.out.println("after-syntax-err same-conn: " + query(c, "SELECT COUNT(*) FROM tj40"));
            } catch (SQLException e) {
                System.out.println("after-syntax-err same-conn BROKEN: " + firstLine(e.getMessage()));
            }
            // control: valid BMP char
            try {
                System.out.println("bmp ok: " + query(c, "SELECT (('" + '\u00E9' + "')||('x')) FROM tj40"));
            } catch (SQLException e) {
                System.out.println("bmp FAILED: " + firstLine(e.getMessage()));
            }
            // paired surrogate
            try {
                System.out.println("paired: " + query(c, "SELECT COUNT(*) FROM (SELECT (('" + "\uD83D\uDE00" + "')||('x')) AS s FROM tj40) AS q"));
            } catch (SQLException e) {
                System.out.println("paired FAILED: " + firstLine(e.getMessage()));
            }
        }
        try (Connection c2 = DriverManager.getConnection(url, "monetdb", "monetdb")) {
            System.out.println("fresh-conn: " + query(c2, "SELECT COUNT(*) FROM tj40"));
        }
    }
    static void exec(Connection c, String sql) {
        try (Statement s = c.createStatement()) { s.execute(sql); }
        catch (SQLException e) { System.out.println("exec err: " + firstLine(e.getMessage())); }
    }
    static String query(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next(); return r.getString(1);
        }
    }
    static String firstLine(String m) { return m == null ? "null" : m.lines().findFirst().orElse("null"); }
}
