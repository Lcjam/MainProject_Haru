package com.example.demo.service;

import com.example.demo.dto.board.CommentCreateRequest;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.CommentMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.model.board.Board;
import com.example.demo.model.board.BoardMember;
import com.example.demo.model.board.Comment;
import com.example.demo.model.board.Post;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CommentServiceTest {
    private static final long POST = 1;
    private static final long BOARD = 2;
    private static final long PARENT = 3;
    private static final long REPLY = 4;
    private static final String HOST = "host@example.test";
    private static final String POST_AUTHOR = "author@example.test";
    private static final String OTHER = "other@example.test";

    private final CommentMapper comments = mock(CommentMapper.class);
    private final PostMapper posts = mock(PostMapper.class);
    private final BoardMapper boards = mock(BoardMapper.class);
    private final BoardMemberMapper members = mock(BoardMemberMapper.class);
    private final CommentService service = new CommentService(comments, posts, boards, members);

    @BeforeEach
    void setUp() {
        when(posts.getPostById(POST)).thenReturn(Post.builder().boardId(BOARD).authorEmail(HOST).build());
        when(boards.findBoardById(BOARD)).thenReturn(Board.builder().id(BOARD).hostEmail(HOST).build());
        when(comments.getCommentById(PARENT))
                .thenReturn(Comment.builder().id(PARENT).postId(POST).authorEmail(HOST).build());
        when(comments.getCommentById(REPLY))
                .thenReturn(Comment.builder().id(REPLY).postId(POST).parentId(PARENT).authorEmail(HOST).build());
    }

    @Test
    void createReplyLocksBeforeReadingAndWriting() {
        doAnswer(invocation -> {
            Comment reply = invocation.getArgument(0);
            reply.setId(REPLY);
            return null;
        }).when(comments).createComment(any(Comment.class));
        when(comments.countRepliesByParentId(PARENT)).thenReturn(1);
        when(comments.countCommentsByPostId(POST)).thenReturn(2);

        assertEquals(REPLY, service.createComment(HOST, new CommentCreateRequest(POST, PARENT, "reply")).getId());

        InOrder order = inOrder(posts, comments);
        order.verify(posts).lockPost(POST);
        order.verify(posts).getPostById(POST);
        order.verify(comments).createComment(any(Comment.class));
        order.verify(comments).updateReplyCount(PARENT, 1);
        order.verify(comments).updatePostCommentCount(POST, 2);
    }

    @Test
    void deleteReplyLocksBeforeReadingAndWritingAndRecounts() {
        when(comments.deleteComment(REPLY)).thenReturn(1);
        when(comments.countCommentsByPostId(POST)).thenReturn(1);

        service.deleteComment(HOST, REPLY);

        InOrder order = inOrder(posts, comments);
        order.verify(comments).getCommentById(REPLY);
        order.verify(posts).lockPost(POST);
        order.verify(posts).getPostById(POST);
        order.verify(comments).deleteComment(REPLY);
        order.verify(comments).updateReplyCount(PARENT, 0);
        order.verify(comments).updatePostCommentCount(POST, 1);
    }

    @Test
    void deleteWithoutChangingRowReturnsMissingWithoutRecounting() {
        var error = assertThrows(IllegalArgumentException.class, () -> service.deleteComment(HOST, REPLY));

        assertEquals("댓글을 찾을 수 없습니다.", error.getMessage());
        verify(comments).deleteComment(REPLY);
        verify(comments, never()).countRepliesByParentId(PARENT);
        verify(comments, never()).countCommentsByPostId(POST);
    }

    @ParameterizedTest
    @CsvSource({
            HOST + ",        ,      ,       true",
            OTHER + ",       ADMIN, ACTIVE, true",
            OTHER + ",       ADMIN, BANNED, false",
            OTHER + ",       ADMIN, PENDING,false",
            OTHER + ",       MEMBER,ACTIVE, false",
            OTHER + ",       ,      ,       false",
            POST_AUTHOR + ", MEMBER,ACTIVE, true",
            POST_AUTHOR + ", MEMBER,BANNED, false",
            POST_AUTHOR + ", MEMBER,PENDING,false",
            POST_AUTHOR + ", ,      ,       false"
    })
    void deleteAnotherUsersCommentRequiresHostOrActiveAdminOrActivePostAuthor(
            String actor, String role, String status, boolean allowed) {
        when(posts.getPostById(POST)).thenReturn(Post.builder().boardId(BOARD).authorEmail(POST_AUTHOR).build());
        when(comments.getCommentById(PARENT))
                .thenReturn(Comment.builder().id(PARENT).postId(POST).authorEmail("commenter@example.test").build());
        if (role != null) {
            when(members.findBoardMemberByEmailAndBoardId(actor, BOARD))
                    .thenReturn(BoardMember.builder().role(role).status(status).build());
        }

        if (allowed) {
            when(comments.deleteComment(PARENT)).thenReturn(1);
            when(comments.countCommentsByPostId(POST)).thenReturn(2);

            service.deleteComment(actor, PARENT);

            verify(comments).deleteComment(PARENT);
            verify(comments).updatePostCommentCount(POST, 2);
            verify(comments, never()).countRepliesByParentId(PARENT);
        } else {
            var error = assertThrows(IllegalArgumentException.class, () -> service.deleteComment(actor, PARENT));

            assertEquals("댓글 작성자, 게시판 관리자, 게시글 작성자만 삭제할 수 있습니다.", error.getMessage());
            verify(comments, never()).deleteComment(PARENT);
            verify(comments, never()).countCommentsByPostId(POST);
        }
    }
}
