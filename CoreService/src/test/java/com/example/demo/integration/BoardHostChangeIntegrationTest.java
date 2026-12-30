package com.example.demo.integration;

import com.example.demo.controller.BoardController;
import com.example.demo.dto.board.BoardCreateRequest;
import com.example.demo.dto.board.BoardResponse;
import com.example.demo.integration.support.MySqlTestDatabase;
import com.example.demo.mapper.UserMapper;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.service.BoardService;
import com.example.demo.service.FileStorageService;
import com.example.demo.service.PostService;
import com.example.demo.util.TokenUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("mysql")
class BoardHostChangeIntegrationTest {
    private static final long BOARD = 400;
    private static final long POST = 401;
    private static final long OTHER_BOARD = 402;
    private static final String HOST = "host@r03.example.test";
    private static final String MEMBER = "member@r03.example.test";
    private static final String OTHER = "outsider@r03.example.test";
    private static final String INVITEE = "invitee@r03.example.test";
    private static final String DENIED = "호스트 변경 권한이 없습니다.";
    private static final String INELIGIBLE = "새 호스트는 현재 활성 멤버여야 합니다.";

    private MySqlTestDatabase database;
    private BoardMapper boards;
    private BoardMemberMapper realMembers;
    private BoardMemberMapper members;
    private BoardController controller;
    private PostService postService;

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        database.seedFixture();
        var jdbc = database.jdbc();
        jdbc.update("INSERT INTO board_members (board_id, user_email, role, status) VALUES (?, ?, 'HOST', 'ACTIVE')",
                BOARD, HOST);
        jdbc.update("INSERT INTO board_members (board_id, user_email, role, status) VALUES (?, ?, 'MEMBER', 'ACTIVE')",
                BOARD, OTHER);
        jdbc.update("INSERT INTO board_posts (id, board_id, author_email, title, content) VALUES (?, ?, ?, 'post', 'fixture')",
                POST, BOARD, OTHER);

        var session = database.sqlSession();
        boards = mock(BoardMapper.class, delegatesTo(session.getMapper(BoardMapper.class)));
        realMembers = session.getMapper(BoardMemberMapper.class);
        members = mock(BoardMemberMapper.class, delegatesTo(realMembers));
        var tokens = mock(TokenUtils.class);
        when(tokens.requireEmail(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        var files = mock(FileStorageService.class);
        controller = new BoardController(transactional(new BoardService(
                boards, members, session.getMapper(UserMapper.class), tokens, files)), tokens);
        postService = transactional(new PostService(session.getMapper(PostMapper.class), boards, members, files));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (database != null) database.close();
    }

    @Test
    void storesHostAndTransfersPermissionsUsingCanonicalEmail() {
        var response = changeHost("MEMBER@r03.example.test");
        assertEquals(MEMBER, response.getHostEmail());
        assertEquals("r03-member", response.getHostName());
        assertHostState(MEMBER);
        assertEquals("ADMIN", role(HOST));

        var request = new BoardCreateRequest("renamed board", "new description", null);
        assertEquals("게시판 수정 권한이 없습니다.", assertThrows(IllegalArgumentException.class,
                () -> controller.updateBoard(HOST, BOARD, request)).getMessage());
        assertEquals(200, controller.updateBoard(MEMBER, BOARD, request).getStatusCode().value());
        assertEquals("renamed board", boards.findBoardById(BOARD).getName());
        assertEquals("new description", boards.findBoardById(BOARD).getDescription());
        assertHostState(MEMBER);

        postService.deletePost(MEMBER, POST);
        assertEquals(1, database.jdbc().queryForObject("SELECT is_deleted FROM board_posts WHERE id = ?", Integer.class, POST));
        long memberId = realMembers.findMemberByBoardIdAndUserEmail(BOARD, OTHER).getId();
        assertEquals(200, controller.kickMember(MEMBER, BOARD, memberId).getStatusCode().value());
        assertEquals("BANNED", realMembers.findMemberById(memberId).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {MEMBER, OTHER})
    void repairsExistingSplitBetweenBoardAndMemberHost(String target) {
        database.jdbc().update("UPDATE board_members SET role = 'ADMIN' WHERE board_id = ? AND user_email = ?", BOARD, HOST);
        database.jdbc().update("UPDATE board_members SET role = 'HOST' WHERE board_id = ? AND user_email = ?", BOARD, MEMBER);

        assertEquals(target, changeHost(target).getHostEmail());
        assertHostState(target);
        assertEquals("ADMIN", role(HOST));
        if (OTHER.equals(target)) assertEquals("MEMBER", role(MEMBER));
    }

    @Test
    void preservesHostOfAnotherBoardAndExistingAdmin() {
        var jdbc = database.jdbc();
        jdbc.update("INSERT INTO boards (id, name, host_email, status) VALUES (?, 'another board', ?, 'ACTIVE')",
                OTHER_BOARD, OTHER);
        jdbc.update("INSERT INTO board_members (board_id, user_email, role, status) VALUES (?, ?, 'HOST', 'ACTIVE')",
                OTHER_BOARD, OTHER);
        jdbc.update("UPDATE board_members SET role = 'ADMIN' WHERE board_id = ? AND user_email = ?", BOARD, OTHER);

        changeHost(MEMBER);

        assertHostState(MEMBER);
        assertEquals("HOST", realMembers.findMemberByBoardIdAndUserEmail(OTHER_BOARD, OTHER).getRole());
        assertEquals("ADMIN", role(OTHER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "BANNED"})
    void demotesStaleInactiveHostWithoutChangingMembershipStatus(String status) {
        database.jdbc().update("UPDATE board_members SET role = 'HOST', status = ? WHERE board_id = ? AND user_email = ?",
                status, BOARD, OTHER);

        changeHost(MEMBER);

        assertHostState(MEMBER);
        var staleHost = realMembers.findMemberByBoardIdAndUserEmail(BOARD, OTHER);
        assertEquals("MEMBER", staleHost.getRole());
        assertEquals(status, staleHost.getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transfersWhileAnotherTransactionHoldsPendingInvitationByPrimaryKey(boolean accepts) throws Exception {
        database.jdbc().update("UPDATE board_members SET status = 'PENDING' WHERE board_id = ? AND user_email = ?", BOARD, OTHER);
        long invitationId = realMembers.findMemberByBoardIdAndUserEmail(BOARD, OTHER).getId();
        var executor = Executors.newSingleThreadExecutor();
        try (var connection = database.dataSource().getConnection();
             var statement = connection.prepareStatement("SELECT id FROM board_members WHERE id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            statement.setLong(1, invitationId);
            try (var lockedRow = statement.executeQuery()) {
                assertTrue(lockedRow.next());
                assertEquals(MEMBER, executor.submit(() -> changeHost(MEMBER).getHostEmail()).get(5, TimeUnit.SECONDS));
            }
            String finishInvitation = accepts
                    ? "UPDATE board_members SET status = 'ACTIVE' WHERE id = ?"
                    : "DELETE FROM board_members WHERE id = ?";
            try (var change = connection.prepareStatement(finishInvitation)) {
                change.setLong(1, invitationId);
                assertEquals(1, change.executeUpdate());
            }
            connection.commit();
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertHostState(MEMBER);
        var invitation = realMembers.findMemberById(invitationId);
        if (accepts) {
            assertEquals("MEMBER", invitation.getRole());
            assertEquals("ACTIVE", invitation.getStatus());
        } else {
            assertNull(invitation);
        }
    }

    @Test
    void demotesStaleHostInvitationCommittedAfterInitialRead() {
        database.jdbc().update("""
                INSERT INTO Users (email, password_hash, name, nickname, login_method, social_provider, account_status, authority)
                VALUES (?, 'fixture', 'Invitee', 'r03-invitee', 'EMAIL', 'NONE', 'Active', 'USER')
                """, INVITEE);
        doAnswer(invocation -> {
            var target = realMembers.findMemberByBoardIdAndUserEmail(BOARD, MEMBER);
            var executor = Executors.newSingleThreadExecutor();
            try {
                executor.submit(() -> database.jdbc().update(
                        "INSERT INTO board_members (board_id, user_email, role, status) VALUES (?, ?, 'HOST', 'PENDING')",
                        BOARD, INVITEE)).get(5, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            return target;
        }).when(members).findMemberByBoardIdAndUserEmail(BOARD, MEMBER);

        changeHost(MEMBER);

        assertHostState(MEMBER);
        var invitation = realMembers.findMemberByBoardIdAndUserEmail(BOARD, INVITEE);
        assertEquals("MEMBER", invitation.getRole());
        assertEquals("PENDING", invitation.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {HOST, "HOST@r03.example.test"})
    void rejectsSelfTransferWithoutChangingEitherTable(String target) {
        assertRejected(target, "이미 게시판 호스트입니다.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Withdrawal", "Dormant", "Deactivated"})
    void rejectsInactiveAccountWithoutChangingEitherTable(String status) {
        database.jdbc().update("UPDATE Users SET account_status = ? WHERE email = ?", status, MEMBER);
        assertRejected(MEMBER, INELIGIBLE);
        verify(boards, never()).changeHost(BOARD, HOST, MEMBER);
    }

    @Test
    void transfersWhenOldHostHasNoMembershipWithoutCreatingOne() {
        database.jdbc().update("DELETE FROM board_members WHERE board_id = ? AND user_email = ?", BOARD, HOST);

        assertEquals(MEMBER, changeHost(MEMBER).getHostEmail());
        assertHostState(MEMBER);
        assertEquals(0, database.jdbc().queryForObject(
                "SELECT COUNT(*) FROM board_members WHERE board_id = ? AND user_email = ?", Integer.class, BOARD, HOST));
    }

    @Test
    void ordinaryBoardEditPreservesTheHostAndRoles() {
        var request = new BoardCreateRequest("edited board", "edited description", null);
        assertEquals(200, controller.updateBoard(HOST, BOARD, request).getStatusCode().value());
        assertEquals("edited board", boards.findBoardById(BOARD).getName());
        assertEquals("edited description", boards.findBoardById(BOARD).getDescription());
        assertHostState(HOST);
        assertEquals("MEMBER", role(MEMBER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "BANNED"})
    void rejectsInactiveMemberWithoutChangingEitherTable(String status) {
        database.jdbc().update("UPDATE board_members SET status = ? WHERE board_id = ? AND user_email = ?", status, BOARD, MEMBER);
        assertRejected(MEMBER, INELIGIBLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"withdrawal", "ban", "deletion"})
    void rollsBackIfMemberBecomesIneligibleAfterInitialRead(String change) {
        doAnswer(invocation -> {
            var target = realMembers.findMemberByBoardIdAndUserEmail(BOARD, MEMBER);
            var executor = Executors.newSingleThreadExecutor();
            try {
                executor.submit(() -> switch (change) {
                    case "withdrawal" -> database.jdbc().update(
                            "UPDATE Users SET account_status = 'Withdrawal' WHERE email = ?", MEMBER);
                    case "ban" -> database.jdbc().update(
                            "UPDATE board_members SET status = 'BANNED' WHERE id = ?", target.getId());
                    case "deletion" -> database.jdbc().update("DELETE FROM board_members WHERE id = ?", target.getId());
                    default -> throw new IllegalArgumentException(change);
                })
                        .get(5, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            return target;
        }).when(members).findMemberByBoardIdAndUserEmail(BOARD, MEMBER);

        var boardBefore = database.jdbc().queryForMap("SELECT * FROM boards WHERE id = ?", BOARD);
        assertEquals(INELIGIBLE, assertThrows(IllegalArgumentException.class, () -> changeHost(MEMBER)).getMessage());
        assertEquals(boardBefore, database.jdbc().queryForMap("SELECT * FROM boards WHERE id = ?", BOARD));
        assertHostState(HOST);
        var candidate = realMembers.findMemberByBoardIdAndUserEmail(BOARD, MEMBER);
        if ("deletion".equals(change)) {
            assertNull(candidate);
        } else {
            assertEquals("MEMBER", candidate.getRole());
            assertEquals("withdrawal".equals(change) ? "ACTIVE" : "BANNED", candidate.getStatus());
        }
    }

    @Test
    void concurrentTransfersFromSameHostAllowOnlyOneWinner() throws Exception {
        var realBoards = database.sqlSession().getMapper(BoardMapper.class);
        var bothRead = new CountDownLatch(2);
        doAnswer(invocation -> {
            var board = realBoards.findBoardById(BOARD);
            bothRead.countDown();
            assertTrue(bothRead.await(5, TimeUnit.SECONDS));
            return board;
        }).when(boards).findBoardById(BOARD);

        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> transferOutcome(MEMBER));
            var second = executor.submit(() -> transferOutcome(OTHER));
            String one = first.get(10, TimeUnit.SECONDS);
            String two = second.get(10, TimeUnit.SECONDS);
            assertTrue((MEMBER.equals(one) && DENIED.equals(two)) || (DENIED.equals(one) && OTHER.equals(two)),
                    () -> "Transfer results: " + one + ", " + two);
            assertHostState(DENIED.equals(one) ? two : one);
            assertEquals("ADMIN", role(HOST));
            assertEquals("MEMBER", role(DENIED.equals(one) ? MEMBER : OTHER));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private String transferOutcome(String target) {
        try {
            return changeHost(target).getHostEmail();
        } catch (IllegalArgumentException exception) {
            return exception.getMessage();
        }
    }

    private BoardResponse changeHost(String target) {
        var response = controller.changeHost(HOST, BOARD, Map.of("newHostEmail", target));
        assertEquals(200, response.getStatusCode().value());
        return (BoardResponse) response.getBody().getData();
    }

    private void assertRejected(String target, String message) {
        var boardBefore = database.jdbc().queryForMap("SELECT * FROM boards WHERE id = ?", BOARD);
        var membersBefore = database.jdbc().queryForList("SELECT * FROM board_members WHERE board_id = ? ORDER BY id", BOARD);
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> changeHost(target)).getMessage());
        assertEquals(boardBefore, database.jdbc().queryForMap("SELECT * FROM boards WHERE id = ?", BOARD));
        assertEquals(membersBefore, database.jdbc().queryForList("SELECT * FROM board_members WHERE board_id = ? ORDER BY id", BOARD));
    }

    private void assertHostState(String expected) {
        assertEquals(expected, database.jdbc().queryForObject("SELECT host_email FROM boards WHERE id = ?", String.class, BOARD));
        assertEquals(List.of(expected), database.jdbc().queryForList(
                "SELECT user_email FROM board_members WHERE board_id = ? AND role = 'HOST'", String.class, BOARD));
    }

    private String role(String email) {
        return realMembers.findMemberByBoardIdAndUserEmail(BOARD, email).getRole();
    }

    private <T> T transactional(T service) {
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(database.dataSource()),
                new AnnotationTransactionAttributeSource()));
        @SuppressWarnings("unchecked")
        T result = (T) proxy.getProxy();
        return result;
    }
}
