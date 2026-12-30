package com.example.demo.integration;

import com.example.demo.controller.board.CommentController;
import com.example.demo.controller.board.PostController;
import com.example.demo.dto.response.ApiResponse;
import com.example.demo.integration.support.MySqlTestDatabase;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.CommentMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.service.CommentService;
import com.example.demo.service.FileStorageService;
import com.example.demo.service.PostService;
import com.example.demo.util.TokenUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("mysql")
class BoardDeletePermissionIntegrationTest {
    private static final long BOARD = 400;
    private static final long POST = 401;
    private static final long PARENT = 402;
    private static final long REPLY = 403;
    private static final String POST_DENIED = "게시글 작성자 또는 게시판 관리자만 삭제할 수 있습니다.";
    private static final String COMMENT_DENIED = "댓글 작성자, 게시판 관리자, 게시글 작성자만 삭제할 수 있습니다.";
    private static final String POST_MISSING = "게시글을 찾을 수 없습니다.";
    private static final String COMMENT_MISSING = "댓글을 찾을 수 없습니다.";

    private MySqlTestDatabase database;
    private PostMapper realPosts;
    private PostMapper posts;
    private PostController postController;
    private CommentController commentController;

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        database.seedFixture();
        addMember("commenter", "MEMBER", "ACTIVE");
        addMember("admin", "ADMIN", "ACTIVE");
        addMember("banned-admin", "ADMIN", "BANNED");
        addMember("pending-admin", "ADMIN", "PENDING");
        addMember("regular", "MEMBER", "ACTIVE");

        var jdbc = database.jdbc();
        jdbc.update("""
                INSERT INTO board_posts (id, board_id, author_email, title, content, comment_count)
                VALUES (?, ?, ?, 'post', 'fixture', 2)
                """, POST, BOARD, email("member"));
        jdbc.update("INSERT INTO board_post_images (post_id, image_url) VALUES (?, 'fixture.png')", POST);
        jdbc.update("""
                INSERT INTO board_comments (id, post_id, author_email, content, reply_count)
                VALUES (?, ?, ?, 'parent', 1)
                """, PARENT, POST, email("host"));
        jdbc.update("""
                INSERT INTO board_comments (id, post_id, parent_id, author_email, content, depth)
                VALUES (?, ?, ?, ?, 'reply', 1)
                """, REPLY, POST, PARENT, email("commenter"));

        var session = database.sqlSession();
        var boards = session.getMapper(BoardMapper.class);
        var members = session.getMapper(BoardMemberMapper.class);
        realPosts = session.getMapper(PostMapper.class);
        posts = mock(PostMapper.class, delegatesTo(realPosts));
        TokenUtils tokens = mock(TokenUtils.class);
        when(tokens.getEmailFromAuthHeader(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        postController = new PostController(
                transactional(new PostService(posts, boards, members, mock(FileStorageService.class))), tokens);
        commentController = new CommentController(
                transactional(new CommentService(session.getMapper(CommentMapper.class), posts, boards, members)), tokens);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (database != null) database.close();
    }

    @ParameterizedTest(name = "post deletion by {0}, membership override {1}")
    @CsvSource({
            "member,        ACTIVE, true",
            "member,        BANNED, true",
            "host,          ,       true",
            "admin,         ,       true",
            "banned-admin,  ,       false",
            "pending-admin, ,       false",
            "regular,       ,       false",
            "outsider,      ,       false"
    })
    void deletePostChecksRoleAndPreservesStateWhenDenied(String actor, String status, boolean allowed) {
        changeStatus(actor, status);
        var response = postController.deletePost(email(actor), BOARD, POST);

        assertPostState(allowed);
        assertCommentState(false);
        assertResponse(response, allowed ? 200 : 400, allowed ? "게시글이 삭제되었습니다." : POST_DENIED);
        if (allowed) {
            assertResponse(postController.deletePost(email(actor), BOARD, POST), 400, POST_MISSING);
            assertPostState(true);
        }
    }

    @ParameterizedTest(name = "reply deletion by {0}, membership override {1}")
    @CsvSource({
            "commenter,     ACTIVE, true",
            "commenter,     BANNED, true",
            "host,          ,       true",
            "admin,         ,       true",
            "banned-admin,  ,       false",
            "pending-admin, ,       false",
            "regular,       ,       false",
            "outsider,      ,       false",
            "member,        ACTIVE, true",
            "member,        BANNED, false",
            "member,        PENDING,false"
    })
    void deleteReplyChecksRoleAndRecountsOnlyOnSuccess(String actor, String status, boolean allowed) {
        changeStatus(actor, status);
        var response = commentController.deleteComment(email(actor), POST, REPLY);

        assertCommentState(allowed);
        assertPostState(false);
        assertResponse(response, allowed ? 200 : 400, allowed ? "댓글이 삭제되었습니다." : COMMENT_DENIED);
        if (allowed) {
            assertResponse(commentController.deleteComment(email(actor), POST, REPLY), 400, COMMENT_MISSING);
            assertCommentState(true);
        }
    }

    @Test
    void concurrentHostPostDeletes_returnOneSuccessAndOneMissing() throws Exception {
        CountDownLatch bothRead = new CountDownLatch(2);
        doAnswer(invocation -> {
            var post = realPosts.getPostById(POST);
            bothRead.countDown();
            assertTrue(bothRead.await(5, TimeUnit.SECONDS));
            return post;
        }).when(posts).getPostById(POST);

        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> postController.deletePost(email("host"), BOARD, POST));
            var second = executor.submit(() -> postController.deletePost(email("host"), BOARD, POST));
            var one = first.get(10, TimeUnit.SECONDS);
            var two = second.get(10, TimeUnit.SECONDS);

            assertResponse(one.getStatusCode().value() == 200 ? one : two, 200, "게시글이 삭제되었습니다.");
            assertResponse(one.getStatusCode().value() == 200 ? two : one, 400, POST_MISSING);
            assertPostState(true);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private void addMember(String actor, String role, String status) {
        database.jdbc().update("""
                INSERT INTO Users (email, password_hash, name, nickname, login_method, social_provider, account_status, authority)
                VALUES (?, 'fixture', ?, ?, 'EMAIL', 'NONE', 'Active', 'USER')
                """, email(actor), actor, actor);
        database.jdbc().update("INSERT INTO board_members (board_id, user_email, role, status) VALUES (?, ?, ?, ?)",
                BOARD, email(actor), role, status);
    }

    private void changeStatus(String actor, String status) {
        if (status != null) {
            assertEquals(1, database.jdbc().update("UPDATE board_members SET status = ? WHERE board_id = ? AND user_email = ?",
                    status, BOARD, email(actor)));
        }
    }

    private void assertPostState(boolean deleted) {
        assertEquals(deleted ? 1 : 0, scalar("SELECT is_deleted FROM board_posts WHERE id = ?", POST));
        assertEquals(deleted ? 0 : 1, scalar("SELECT COUNT(*) FROM board_post_images WHERE post_id = ?", POST));
    }

    private void assertCommentState(boolean replyDeleted) {
        assertEquals(replyDeleted ? 1 : 0, scalar("SELECT is_deleted FROM board_comments WHERE id = ?", REPLY));
        assertEquals(0, scalar("SELECT is_deleted FROM board_comments WHERE id = ?", PARENT));
        assertEquals(replyDeleted ? 1 : 2, scalar("SELECT comment_count FROM board_posts WHERE id = ?", POST));
        assertEquals(replyDeleted ? 0 : 1, scalar("SELECT reply_count FROM board_comments WHERE id = ?", PARENT));
    }

    private int scalar(String sql, long id) {
        return database.jdbc().queryForObject(sql, Integer.class, id);
    }

    private static String email(String actor) {
        return actor + "@r03.example.test";
    }

    private static void assertResponse(ResponseEntity<ApiResponse<String>> response, int status, String data) {
        assertEquals(status, response.getStatusCode().value());
        assertEquals(data, response.getBody().getData());
    }

    private <T> T transactional(T service) {
        ProxyFactory proxy = new ProxyFactory(service);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(database.dataSource()),
                new AnnotationTransactionAttributeSource()));
        @SuppressWarnings("unchecked")
        T result = (T) proxy.getProxy();
        return result;
    }
}
