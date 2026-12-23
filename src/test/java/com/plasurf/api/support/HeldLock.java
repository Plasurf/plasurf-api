package com.plasurf.api.support;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 다른 연결에서 sql을 실행한 채 커밋하지 않고 있는 잠금. 요청을 원하는 자리에 세워 두고 동시 실행을 재현할 때 쓴다.
 * pg_blocking_pids로 기다리는 이유: 다른 잠금을 기다리는 연결을 세지 않는다.
 */
public final class HeldLock implements AutoCloseable {

    private static final String PREPARE = "SET LOCAL lock_timeout = '5s'";
    /**
     * 한 행을 여러 요청이 기다리면 둘째부터는 잠금을 쥔 연결이 아니라 앞선 대기자에 막힌 것으로 나온다.
     * 그래서 이 연결에 직접 막힌 연결에서 시작해 그 연결들에 막힌 것까지 센다. 관계없는 잠금 대기는 세지 않는다.
     */
    private static final String COUNT_BLOCKED = "WITH RECURSIVE blocked(pid) AS (SELECT a.pid FROM pg_stat_activity a "
            + "WHERE ? = ANY(pg_blocking_pids(a.pid)) UNION SELECT a.pid FROM pg_stat_activity a "
            + "JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid))) SELECT count(*) FROM blocked";

    private final JdbcTemplate observer = PostgresTestDatabase.migrateJdbc();
    private final Connection connection;
    private final int pid;

    private HeldLock(String sql, Object... args) throws SQLException {
        connection = PostgresTestDatabase.migrateJdbc().getDataSource().getConnection();
        try {
            connection.setAutoCommit(false);
            execute(PREPARE);
            execute(sql, args);
            try (Statement statement = connection.createStatement(); var rs = statement.executeQuery("SELECT pg_backend_pid()")) {
                rs.next();
                pid = rs.getInt(1);
            }
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
    }

    /**
     * 5초 안에 잠그지 못하면 바로 실패한다. 그냥 넘어가면 잠금 없이 이어진 요청이 우연히 통과할 수 있다.
     *
     * @param args sql의 ?에 순서대로 넣을 값
     */
    public static HeldLock on(String sql, Object... args) {
        try {
            return new HeldLock(sql, args);
        } catch (SQLException e) {
            throw new AssertionError("잠금을 얻지 못했다", e);
        }
    }

    /** 잠금을 쥔 같은 트랜잭션에서 이어서 실행한다. */
    public void execute(String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = prepare(sql, args)) {
            statement.execute();
        }
    }

    /** 잠금을 쥔 같은 트랜잭션에서 문장을 실행하고 바뀐 행 수를 돌려준다. */
    public int update(String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = prepare(sql, args)) {
            return statement.executeUpdate();
        }
    }

    private PreparedStatement prepare(String sql, Object... args) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) {
            statement.setObject(i + 1, args[i]);
        }
        return statement;
    }

    /** 이 연결에 막힌 요청이 count개가 될 때까지 기다린다. 5초 안에 안 되면 실패한다. */
    public void awaitWaiters(int count) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (observer.queryForObject(COUNT_BLOCKED, Integer.class, pid) >= count) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("요청 " + count + "개가 잠금을 기다리지 않았다");
    }

    public void commit() throws SQLException {
        connection.commit();
    }

    /** 기다리던 요청이 커밋 없이 잠금이 풀린 경우를 만들 때 쓴다. */
    public void rollback() throws SQLException {
        connection.rollback();
    }

    /** 커밋하지 않았으면 되돌린다. */
    @Override
    public void close() throws SQLException {
        try (connection) {
            connection.rollback();
        }
    }
}
