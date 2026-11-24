package com.hbk.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.util.Map.entry;

// Hibernate가 SQLite에서 생략한 관계 제약을 스키마 생성·갱신 직후 설치합니다.
@Component
@DependsOn("entityManagerFactory")
@ConditionalOnProperty(name = "spring.datasource.driver-class-name", havingValue = "org.sqlite.JDBC")
@RequiredArgsConstructor
public class SqliteConstraintMigration implements InitializingBean {
    private static final Map<String, List<ForeignKey>> FOREIGN_KEYS = Map.ofEntries(
            entry("admins", List.of(references("member_id", "member"))),
            entry("adoption_applications", List.of(references("member_id", "member"), references("shelter_animal_id", "shelter_animals"))),
            entry("chat_messages", List.of(cascade("room_id", "chat_rooms"), references("sender_id", "member"))),
            entry("chat_reports", List.of(references("room_id", "chat_rooms"), references("reporter_id", "member"))),
            entry("chat_rooms", List.of(cascade("post_id", "missing_posts"), references("owner_id", "member"), references("guest_id", "member"))),
            entry("community_comments", List.of(references("post_id", "community_posts"), references("member_id", "member"))),
            entry("community_post_likes", List.of(references("post_id", "community_posts"), references("member_id", "member"))),
            entry("community_post_media_urls", List.of(references("post_id", "community_posts"))),
            entry("community_post_reports", List.of(references("post_id", "community_posts"), references("reporter_id", "member"))),
            entry("community_posts", List.of(references("member_id", "member"))),
            entry("missing_post_media_urls", List.of(references("missing_post_id", "missing_posts"))),
            entry("missing_post_reports", List.of(references("post_id", "missing_posts"), references("reporter_id", "member"))),
            entry("missing_posts", List.of(references("user_id", "member"))),
            entry("notifications", List.of(references("member_id", "member"))),
            entry("volunteer_applications", List.of(references("member_id", "member"), references("post_id", "volunteer_posts")))
    );

    private static final List<String> UNIQUE_INDEXES = List.of(
            "create unique index if not exists uq_chat_rooms_post_guest on chat_rooms (post_id, guest_id)",
            "create unique index if not exists uq_chat_reports_room_reporter on chat_reports (room_id, reporter_id)",
            "create unique index if not exists uq_missing_post_reports_post_reporter on missing_post_reports (post_id, reporter_id)",
            "create unique index if not exists uq_community_post_reports_post_reporter on community_post_reports (post_id, reporter_id)",
            "create unique index if not exists uq_community_post_likes_post_member on community_post_likes (post_id, member_id)"
    );

    private final DataSource dataSource;

    @Override
    public void afterPropertiesSet() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            if (!connection.getAutoCommit()) {
                throw new SQLException("SQLite 스키마 갱신은 자동 커밋 연결이 필요합니다.");
            }
            try (ResultSet result = sql.executeQuery("pragma foreign_keys")) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new SQLException("SQLite JDBC 주소에 foreign_keys=on을 설정해 주세요.");
                }
            }

            // 외래키가 있는 테이블도 원래 이름으로 교체한 뒤, 커밋 전에 전체 참조를 검증합니다.
            sql.execute("pragma foreign_keys = off");
            try {
                sql.execute("begin immediate");
                try {
                    for (var table : FOREIGN_KEYS.entrySet()) {
                        addForeignKeys(sql, table.getKey(), table.getValue());
                    }
                    for (String index : UNIQUE_INDEXES) {
                        sql.execute(index);
                    }
                    try (ResultSet violations = sql.executeQuery("pragma foreign_key_check")) {
                        if (violations.next()) {
                            throw new SQLException("SQLite에 연결 대상이 없는 기존 데이터가 있습니다. 테이블: "
                                    + violations.getString("table") + ", rowid: " + violations.getLong("rowid"));
                        }
                    }
                    sql.execute("commit");
                } catch (SQLException error) {
                    try {
                        sql.execute("rollback");
                    } catch (SQLException rollbackError) {
                        error.addSuppressed(rollbackError);
                    }
                    throw error;
                }
            } finally {
                sql.execute("pragma foreign_keys = on");
            }
        }
    }

    private void addForeignKeys(Statement sql, String table, List<ForeignKey> expected) throws SQLException {
        List<ForeignKey> missing = new ArrayList<>(expected);
        try (ResultSet existing = sql.executeQuery("pragma foreign_key_list(" + identifier(table) + ")")) {
            while (existing.next()) {
                if ("id".equalsIgnoreCase(existing.getString("to"))) {
                    String column = existing.getString("from");
                    String parent = existing.getString("table");
                    missing.removeIf(key -> key.column().equalsIgnoreCase(column) && key.parent().equalsIgnoreCase(parent));
                }
            }
        }
        if (missing.isEmpty()) return;

        String definition;
        try (ResultSet result = sql.executeQuery("select sql from sqlite_schema where type = 'table' and name = '" + table + "'")) {
            if (!result.next()) throw new SQLException("SQLite 테이블을 찾을 수 없습니다: " + table);
            definition = result.getString("sql");
        }
        int open = definition.indexOf('(');
        int close = definition.lastIndexOf(')');
        if (open < 0 || close <= open) throw new SQLException("SQLite 테이블 정의를 읽을 수 없습니다: " + table);

        List<String> columns = new ArrayList<>();
        try (ResultSet result = sql.executeQuery("pragma table_info(" + identifier(table) + ")")) {
            while (result.next()) columns.add(identifier(result.getString("name")));
        }
        List<String> schemaObjects = new ArrayList<>();
        try (ResultSet result = sql.executeQuery("select sql from sqlite_schema where tbl_name = '" + table
                + "' and type in ('index', 'trigger') and sql is not null order by type, name")) {
            while (result.next()) schemaObjects.add(result.getString("sql"));
        }

        String temporaryTable = identifier("finddog_new_" + table);
        String columnList = String.join(", ", columns);
        List<String> constraints = missing.stream().map(ForeignKey::definition).toList();
        sql.execute("create table " + temporaryTable + definition.substring(open, close)
                + ", " + String.join(", ", constraints) + definition.substring(close));
        sql.execute("insert into " + temporaryTable + " (" + columnList + ") select "
                + columnList + " from " + identifier(table));
        sql.execute("drop table " + identifier(table));
        sql.execute("alter table " + temporaryTable + " rename to " + identifier(table));
        for (String schemaObject : schemaObjects) {
            sql.execute(schemaObject);
        }
    }

    private static ForeignKey references(String column, String parent) {
        return new ForeignKey(column, parent, false);
    }

    private static ForeignKey cascade(String column, String parent) {
        return new ForeignKey(column, parent, true);
    }

    private static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private record ForeignKey(String column, String parent, boolean cascade) {
        String definition() {
            return "foreign key (" + identifier(column) + ") references " + identifier(parent) + " (id)"
                    + (cascade ? " on delete cascade" : "");
        }
    }
}
