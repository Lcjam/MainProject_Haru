package com.example.demo.integration;

import com.example.demo.controller.board.CommentController;
import com.example.demo.controller.board.PostReactionController;
import com.example.demo.dto.board.CommentCreateRequest;
import com.example.demo.integration.support.MySqlTestDatabase;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.CommentMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.mapper.board.PostReactionMapper;
import com.example.demo.model.board.Comment;
import com.example.demo.model.board.PostReaction;
import com.example.demo.service.CommentService;
import com.example.demo.service.PostReactionService;
import com.example.demo.util.TokenUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("mysql")
class BoardCounterIntegrationTest {
    private static final long POST = 401;
    private static final String HOST = "host@r03.example.test";
    private static final String MEMBER = "member@r03.example.test";

    private MySqlTestDatabase database;
    private PostMapper realPosts;
    private PostMapper posts;
    private CommentMapper realComments;
    private CommentMapper comments;
    private PostReactionMapper realReactions;
    private PostReactionMapper reactions;
    private CommentService commentService;
    private CommentController commentController;
    private PostReactionController reactionController;
    private ExecutorService executor;

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        database.seedFixture();
        database.jdbc().update("""
                INSERT INTO board_posts (id, board_id, author_email, title, content)
                VALUES (?, 400, ?, 'post', 'fixture')
                """, POST, HOST);

        var session = database.sqlSession();
        var boards = session.getMapper(BoardMapper.class);
        var members = session.getMapper(BoardMemberMapper.class);
        realPosts = session.getMapper(PostMapper.class);
        posts = mock(PostMapper.class, delegatesTo(realPosts));
        realComments = session.getMapper(CommentMapper.class);
        comments = mock(CommentMapper.class, delegatesTo(realComments));
        realReactions = session.getMapper(PostReactionMapper.class);
        reactions = mock(PostReactionMapper.class, delegatesTo(realReactions));
        commentService = transactional(new CommentService(comments, posts, boards, members));

        TokenUtils tokens = mock(TokenUtils.class);
        when(tokens.getEmailFromAuthHeader(any())).thenAnswer(invocation -> invocation.getArgument(0));
        commentController = new CommentController(commentService, tokens);
        reactionController = new PostReactionController(
                transactional(new PostReactionService(reactions, posts, boards, members)), tokens);
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        if (database != null) database.close();
    }

    @Test
    void concurrentCommentAndReplyWrites_lockPostBeforeReadingAndKeepBothCounts() throws Exception {
        long parent = comment(HOST, null);
        long reply = comment(MEMBER, parent);
        assertPostLockedBeforeReading();
        doAnswer(invocation -> {
            assertPostLocked();
            realComments.createComment(invocation.getArgument(0));
            return null;
        }).when(comments).createComment(any());

        comment(HOST, parent);
        together(() -> comment(HOST, parent), () -> commentService.deleteComment(MEMBER, reply));
        assertCommentCounts(3, parent, 2);
    }

    @Test
    void deletingParentLocksBeforeReadingAndDeletingAndKeepsItsReply() {
        long parent = comment(HOST, null);
        long reply = comment(MEMBER, parent);
        assertPostLockedBeforeReading();
        doAnswer(invocation -> {
            assertPostLocked();
            return realComments.deleteComment(parent);
        }).when(comments).deleteComment(parent);

        commentService.deleteComment(HOST, parent);

        assertCommentCounts(1, parent, 1);
        assertEquals(1, scalar("SELECT COUNT(*) FROM board_comments WHERE id = ? AND is_deleted", parent));
        assertEquals(1, scalar("SELECT COUNT(*) FROM board_comments WHERE id = ? AND NOT is_deleted", reply));
    }

    @Test
    void deleteWaitingBehindReplyCreation_recountsTheCommittedReply() throws Exception {
        long parent = comment(HOST, null);
        long reply = comment(MEMBER, parent);
        CountDownLatch readBeforeLock = new CountDownLatch(1);
        CountDownLatch newReplyCommitted = new CountDownLatch(1);
        doAnswer(invocation -> {
            Comment result = realComments.getCommentById(reply);
            readBeforeLock.countDown();
            await(newReplyCommitted);
            return result;
        }).when(comments).getCommentById(reply);

        Future<?> delete = executor.submit(() -> commentService.deleteComment(MEMBER, reply));
        try {
            await(readBeforeLock);
            comment(HOST, parent);
        } finally {
            newReplyCommitted.countDown();
        }
        delete.get(10, TimeUnit.SECONDS);
        assertCommentCounts(2, parent, 1);
    }

    @Test
    void concurrentDuplicateCommentDeletes_countOneRemoval() throws Exception {
        long parent = comment(HOST, null);
        long reply = comment(MEMBER, parent);
        clearInvocations(comments);
        CountDownLatch bothRead = new CountDownLatch(2);
        doAnswer(invocation -> {
            Comment result = realComments.getCommentById(reply);
            bothRead.countDown();
            await(bothRead);
            return result;
        }).when(comments).getCommentById(reply);

        var statuses = new ConcurrentLinkedQueue<Integer>();
        Runnable delete = () -> statuses.add(commentController.deleteComment(MEMBER, POST, reply).getStatusCode().value());
        together(delete, delete);

        assertEquals(List.of(200, 400), statuses.stream().sorted().toList());
        assertCommentCounts(1, parent, 0);
        assertEquals(1, scalar("SELECT COUNT(*) FROM board_comments WHERE id = ? AND is_deleted", reply));
        verify(comments).updateReplyCount(parent, 0);
        verify(comments).updatePostCommentCount(POST, 1);
    }

    @Test
    void zeroRowCommentDelete_leavesStoredCountersAlone() {
        long parent = comment(HOST, null);
        long reply = comment(MEMBER, parent);
        database.jdbc().update("UPDATE board_posts SET comment_count = 7 WHERE id = ?", POST);
        database.jdbc().update("UPDATE board_comments SET reply_count = 6 WHERE id = ?", parent);

        doAnswer(invocation -> 0).when(comments).deleteComment(reply);

        var response = commentController.deleteComment(HOST, POST, reply);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("댓글을 찾을 수 없습니다.", response.getBody().getData());
        assertEquals(7, scalar("SELECT comment_count FROM board_posts WHERE id = ?", POST));
        assertEquals(6, scalar("SELECT reply_count FROM board_comments WHERE id = ?", parent));
        assertEquals(1, scalar("SELECT COUNT(*) FROM board_comments WHERE id = ? AND NOT is_deleted", reply));
    }

    @Test
    void concurrentReactionAdds_lockPostBeforeLookupAndCountEachUserOnce() throws Exception {
        assertReactionReadTakesLock(HOST);
        addLike(HOST);
        deleteReaction(HOST);
        together(() -> addLike(HOST), () -> addLike(MEMBER));
        assertLikes(2);
        deleteReaction(HOST);
        assertLikes(1);
        together(() -> addLike(HOST), () -> addLike(HOST));
        assertLikes(2);
        assertEquals(1, scalar("SELECT COUNT(*) FROM board_post_reactions WHERE post_id = ? AND user_email = ?", POST, HOST));
    }

    @Test
    void concurrentToggles_runInSequenceWithACommentWrite() throws Exception {
        assertReactionReadTakesLock(HOST);
        toggleLike(HOST);
        toggleLike(HOST);
        together(() -> toggleLike(HOST), () -> toggleLike(HOST));
        assertLikes(0);
        together(() -> toggleLike(MEMBER), () -> comment(HOST, null));
        assertLikes(1);
        assertEquals(1, scalar("SELECT comment_count FROM board_posts WHERE id = ?", POST));
    }

    @Test
    void concurrentDuplicateReactionDeletes_countOneRemoval() throws Exception {
        addLike(HOST);
        addLike(MEMBER);
        CountDownLatch bothRead = new CountDownLatch(2);
        doAnswer(invocation -> {
            PostReaction result = realReactions.getUserReaction(POST, HOST);
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                bothRead.countDown();
                await(bothRead);
            }
            return result;
        }).when(reactions).getUserReaction(POST, HOST);

        together(() -> deleteReaction(HOST), () -> deleteReaction(HOST));
        assertLikes(1);
    }

    @Test
    void zeroRowReactionDelete_leavesLikeCountAlone() {
        addLike(HOST);
        doAnswer(invocation -> 0).when(reactions).deleteReaction(POST, HOST);

        deleteReaction(HOST);

        assertLikes(1);
    }

    @Test
    void deleteAfterReactionChanges_usesCurrentTypeAndToggleDoesNotCountLove() throws Exception {
        assertEquals(200, reactionController.addReaction(HOST, POST, Map.of("reactionType", "LOVE"))
                .getStatusCode().value());
        assertLikes(0);
        database.jdbc().update("INSERT INTO board_post_reactions (post_id, user_email, reaction_type) VALUES (?, ?, 'LIKE')", POST, MEMBER);
        database.jdbc().update("UPDATE board_posts SET like_count = 1 WHERE id = ?", POST);
        toggleLike(HOST);
        assertLikes(1);

        addLike(HOST);
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        doAnswer(invocation -> {
            PostReaction result = realReactions.getUserReaction(POST, HOST);
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                checked.countDown();
                await(changed);
            }
            return result;
        }).when(reactions).getUserReaction(POST, HOST);

        Future<?> delete = executor.submit(() -> deleteReaction(HOST));
        try {
            await(checked);
            // Fixture SQL avoids the existing multi-type statistics query error.
            database.transactions().executeWithoutResult(status -> {
                database.jdbc().update("UPDATE board_posts SET like_count = 1 WHERE id = ?", POST);
                realReactions.updateReactionType(POST, HOST, "LOVE");
            });
        } finally {
            changed.countDown();
        }
        delete.get(10, TimeUnit.SECONDS);
        assertLikes(1);
    }

    @Test
    void failureAfterRowAndCounterWrites_rollsBackBoth() {
        long parent = comment(HOST, null);
        doAnswer(invocation -> {
            realComments.updatePostCommentCount(POST, 2);
            assertCommentCounts(2, parent, 1);
            throw new IllegalStateException("forced after comment counters");
        }).when(comments).updatePostCommentCount(POST, 2);
        assertThrows(IllegalStateException.class, () -> comment(MEMBER, parent));
        assertCommentCounts(1, parent, 0);

        doThrow(new IllegalStateException("forced after reaction counter"))
                .when(reactions).getReactionStatistics(POST);
        assertEquals(500, reactionController.addReaction(HOST, POST, Map.of("reactionType", "LIKE"))
                .getStatusCode().value());
        assertLikes(0);
    }

    @Test
    void reactionDeletionFailureAfterCounterWrite_rollsBackBoth() {
        addLike(HOST);
        doAnswer(invocation -> {
            assertLikes(0);
            throw new IllegalStateException("forced after reaction deletion");
        }).when(reactions).getReactionStatistics(POST);

        assertEquals(500, reactionController.deleteReaction(HOST, POST).getStatusCode().value());

        assertLikes(1);
    }

    @Test
    void toggleFailureAfterCounterWrite_rollsBackBoth() {
        doAnswer(invocation -> {
            assertLikes(1);
            throw new IllegalStateException("forced after toggling like");
        }).when(posts).getPostById(POST);

        assertEquals(500, reactionController.toggleLike(HOST, POST).getStatusCode().value());

        assertLikes(0);
    }

    private void assertPostLockedBeforeReading() {
        doAnswer(invocation -> {
            assertPostLocked();
            return realPosts.getPostById(POST);
        }).when(posts).getPostById(POST);
    }

    private void assertReactionReadTakesLock(String email) {
        doAnswer(invocation -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                assertPostLocked();
            }
            return realReactions.getUserReaction(POST, email);
        }).when(reactions).getUserReaction(POST, email);
    }

    private void assertPostLocked() throws SQLException {
        try (var connection = database.dataSource().getConnection(); var statement = connection.createStatement()) {
            SQLException busy = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT id FROM board_posts WHERE id = " + POST + " FOR UPDATE NOWAIT"));
            assertEquals(3572, busy.getErrorCode());
        }
    }

    private long comment(String email, Long parentId) {
        return commentService.createComment(email, new CommentCreateRequest(POST, parentId, "fixture")).getId();
    }

    private void addLike(String email) {
        assertEquals(200, reactionController.addReaction(email, POST, Map.of("reactionType", "LIKE"))
                .getStatusCode().value());
    }

    private void toggleLike(String email) {
        assertEquals(200, reactionController.toggleLike(email, POST).getStatusCode().value());
    }

    private void deleteReaction(String email) {
        assertEquals(200, reactionController.deleteReaction(email, POST).getStatusCode().value());
    }

    private void assertCommentCounts(int comments, long parent, int replies) {
        assertEquals(comments, scalar("SELECT comment_count FROM board_posts WHERE id = ?", POST));
        assertEquals(comments, scalar("SELECT COUNT(*) FROM board_comments WHERE post_id = ? AND NOT is_deleted", POST));
        assertEquals(replies, scalar("SELECT reply_count FROM board_comments WHERE id = ?", parent));
        assertEquals(replies, scalar("SELECT COUNT(*) FROM board_comments WHERE parent_id = ? AND NOT is_deleted", parent));
    }

    private void assertLikes(int likes) {
        assertEquals(likes, scalar("SELECT like_count FROM board_posts WHERE id = ?", POST));
        assertEquals(likes, scalar("SELECT COUNT(*) FROM board_post_reactions WHERE post_id = ? AND reaction_type = 'LIKE'", POST));
    }

    private int scalar(String sql, Object... args) {
        return database.jdbc().queryForObject(sql, Integer.class, args);
    }

    private void together(Runnable first, Runnable second) throws Exception {
        CountDownLatch start = new CountDownLatch(2);
        Future<?> one = executor.submit(() -> { start.countDown(); await(start); first.run(); });
        Future<?> two = executor.submit(() -> { start.countDown(); await(start); second.run(); });
        one.get(10, TimeUnit.SECONDS);
        two.get(10, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "다른 요청이 지정된 단계에 도달해야 한다");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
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
