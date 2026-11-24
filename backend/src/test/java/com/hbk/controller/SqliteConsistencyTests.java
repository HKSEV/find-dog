package com.hbk.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
@TestPropertySource(locations = "classpath:admin-test.properties", properties = {
        "spring.jpa.hibernate.ddl-auto=update",
        "app.demo-data=false",
        "app.admin.email=",
        "app.admin.password="
})
class SqliteConsistencyTests {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    static Path databaseDirectory;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void sqliteProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.driver-class-name", () -> "org.sqlite.JDBC");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + databaseDirectory.resolve("finddog.sqlite")
                + "?foreign_keys=on&busy_timeout=5000");
        registry.add("spring.datasource.username", () -> "");
    }

    @BeforeEach
    void setUp() {
        for (int id = 1; id <= 3; id++) {
            jdbc.update("""
                    insert into member (id, email, nickname, password, name, phone, user_type, marketing_agreed, suspended)
                    values (?, ?, ?, 'test-password', '검증 회원', '01000000000', 'GENERAL', false, false)
                    """, id, "sqlite-" + id + "@example.invalid", "검증" + id);
        }
        jdbc.update("insert into admins (id, member_id, admin_level) values (1, 1, 'ADMIN')");
    }

    @AfterEach
    void tearDown() {
        for (String table : List.of("notifications", "adoption_applications", "shelter_animals",
                "chat_rooms", "missing_posts", "admin_access_tokens", "admins", "member")) {
            jdbc.update("delete from " + table);
        }
    }

    @Test
    void concurrentRefreshAcceptsTheOriginalTokenOnce() throws Exception {
        String authorization = login();
        var replies = concurrently(post("/api/admin/refresh").header("Authorization", authorization),
                post("/api/admin/refresh").header("Authorization", authorization));
        assertEquals(List.of(200, 401), statuses(replies));
        String renewed = "Bearer " + responseToken(replies.stream()
                .filter(reply -> reply.getResponse().getStatus() == 200).findFirst().orElseThrow());
        mvc.perform(get("/api/admin/profile").header("Authorization", authorization)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/profile").header("Authorization", renewed)).andExpect(status().isOk());
        assertEquals(1L, jdbc.queryForObject("select rotation from admin_access_tokens", Long.class));
    }

    @Test
    void concurrentApprovalsKeepTheAnimalAndApplicationsConsistent() throws Exception {
        prepareApplications();
        String authorization = login();
        var replies = concurrently(approval(1, authorization), approval(2, authorization));
        assertEquals(List.of(200, 409), statuses(replies));
        assertEquals(List.of("ADOPTED", "REJECTED"),
                jdbc.queryForList("select status from adoption_applications order by status", String.class));
        assertEquals("COMPLETED", jdbc.queryForObject("select status from shelter_animals where id = 1", String.class));
        assertEquals(2, jdbc.queryForObject("select count(*) from notifications", Integer.class));
    }

    @Test
    void linkedShelterAnimalCannotBeDeletedThroughApiOrSql() throws Exception {
        prepareApplications();
        mvc.perform(delete("/api/admin/registrations/shelterAnimals/1").header("Authorization", login()))
                .andExpect(status().isConflict());
        assertConstraintViolation("FOREIGN KEY", () -> jdbc.update("delete from shelter_animals where id = 1"));
        assertEquals(1, jdbc.queryForObject("select count(*) from shelter_animals", Integer.class));
        assertEquals(2, jdbc.queryForObject("select count(*) from adoption_applications", Integer.class));
    }

    @Test
    void sqliteRejectsOrphanRowsAndDuplicateChatRooms() {
        assertConstraintViolation("FOREIGN KEY", () -> jdbc.update("insert into admins (member_id) values (999)"));
        jdbc.update("insert into missing_posts (id, user_id, title, content, status) values (1, 1, '검증', '검증', 'MISSING')");
        String room = """
                insert into chat_rooms (post_id, owner_id, guest_id, created_at, blocked, guest_left, owner_left)
                values (1, 1, 2, 0, false, false, false)
                """;
        jdbc.update(room);
        assertConstraintViolation("UNIQUE", () -> jdbc.update(room));
        jdbc.update("delete from missing_posts where id = 1");
        assertEquals(0, jdbc.queryForObject("select count(*) from chat_rooms", Integer.class));
    }

    private void prepareApplications() {
        jdbc.update("""
                insert into shelter_animals (id, status, gender, breed, notice_no, reg_date, rescue_location, content, image_url, created_at)
                values (1, 'ACTIVE', 'UNKNOWN', '푸들', '검증 공고', 0, '서울', '검증', '/img/test.png', 0)
                """);
        for (int id = 1; id <= 2; id++) {
            jdbc.update("""
                    insert into adoption_applications (id, member_id, shelter_animal_id, applicant_name, applicant_phone,
                        housing_type, family_agreed, has_pet_experience, status, created_at, updated_at)
                    values (?, ?, 1, '신청자', '01000000000', 'APARTMENT', true, true, 'RECEIVED', 0, 0)
                    """, id, id + 1);
        }
    }

    private String login() throws Exception {
        var result = mvc.perform(post("/api/admin/login").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "sqlite-1@example.invalid", "password": "test-password"}
                                """))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + responseToken(result);
    }

    private String responseToken(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString()).get("token").asText();
    }

    private MockHttpServletRequestBuilder approval(long id, String authorization) {
        return patch("/api/admin/adoption-applications/{id}/status", id)
                .header("Authorization", authorization).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"ADOPTED\"}");
    }

    private List<MvcResult> concurrently(MockHttpServletRequestBuilder first, MockHttpServletRequestBuilder second) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var one = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return mvc.perform(first).andReturn();
            });
            var two = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return mvc.perform(second).andReturn();
            });
            return List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    private List<Integer> statuses(List<MvcResult> replies) {
        return replies.stream().map(result -> result.getResponse().getStatus()).sorted().toList();
    }

    private void assertConstraintViolation(String constraint, Runnable query) {
        var error = assertThrows(DataAccessException.class, query::run);
        assertTrue(error.getMostSpecificCause().getMessage().contains(constraint + " constraint failed"));
    }
}
