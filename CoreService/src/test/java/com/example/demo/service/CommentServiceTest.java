package com.example.demo.service;

import com.example.demo.dto.board.CommentCreateRequest;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.CommentMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.model.board.Board;
import com.example.demo.model.board.Comment;
import com.example.demo.model.board.Post;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private final CommentMapper comments = mock(CommentMapper.class);
    private final PostMapper posts = mock(PostMapper.class);
    private final BoardMapper boards = mock(BoardMapper.class);
    private final CommentService service = new CommentService(comments, posts, boards, mock(BoardMemberMapper.class));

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
        when(comments.deleteComment(REPLY, HOST)).thenReturn(1);
        when(comments.countCommentsByPostId(POST)).thenReturn(1);

        service.deleteComment(HOST, REPLY);

        InOrder order = inOrder(posts, comments);
        order.verify(comments).getCommentById(REPLY);
        order.verify(posts).lockPost(POST);
        order.verify(posts).getPostById(POST);
        order.verify(comments).deleteComment(REPLY, HOST);
        order.verify(comments).updateReplyCount(PARENT, 0);
        order.verify(comments).updatePostCommentCount(POST, 1);
    }

    @Test
    void deleteWithoutChangingRowDoesNotRecount() {
        service.deleteComment(HOST, REPLY);

        verify(comments).deleteComment(REPLY, HOST);
        verify(comments, never()).countRepliesByParentId(PARENT);
        verify(comments, never()).countCommentsByPostId(POST);
    }
}
