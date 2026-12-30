package com.example.demo.service;

import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.mapper.board.PostMapper;
import com.example.demo.model.board.Board;
import com.example.demo.model.board.BoardMember;
import com.example.demo.model.board.Post;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class PostServiceDeleteTest {
    private static final long BOARD = 1;
    private static final long POST = 2;
    private static final String AUTHOR = "author@example.test";
    private static final String HOST = "host@example.test";
    private static final String MEMBER = "member@example.test";

    private final PostMapper posts = mock(PostMapper.class);
    private final BoardMapper boards = mock(BoardMapper.class);
    private final BoardMemberMapper members = mock(BoardMemberMapper.class);
    private final PostService service = new PostService(posts, boards, members, mock(FileStorageService.class));

    @BeforeEach
    void setUp() {
        when(posts.getPostById(POST)).thenReturn(Post.builder().boardId(BOARD).authorEmail(AUTHOR).build());
        when(boards.findBoardById(BOARD)).thenReturn(Board.builder().id(BOARD).hostEmail(HOST).build());
    }

    @ParameterizedTest
    @CsvSource({
            AUTHOR + ", ,      ,       true",
            HOST + ",   ,      ,       true",
            MEMBER + ", ADMIN, ACTIVE, true",
            MEMBER + ", ADMIN, BANNED, false",
            MEMBER + ", ADMIN, PENDING,false",
            MEMBER + ", MEMBER,ACTIVE, false",
            MEMBER + ", ,      ,       false"
    })
    void deletesOnlyForAuthorHostOrActiveAdmin(String actor, String role, String status, boolean allowed) {
        if (role != null) {
            when(members.findBoardMemberByEmailAndBoardId(actor, BOARD))
                    .thenReturn(BoardMember.builder().role(role).status(status).build());
        }
        var order = inOrder(posts);
        if (allowed) {
            when(posts.deletePost(POST)).thenReturn(1);

            service.deletePost(actor, POST);

            order.verify(posts).getPostById(POST);
            order.verify(posts).deletePost(POST);
            order.verify(posts).deletePostImages(POST);
        } else {
            var error = assertThrows(IllegalArgumentException.class, () -> service.deletePost(actor, POST));

            assertEquals("게시글 작성자 또는 게시판 관리자만 삭제할 수 있습니다.", error.getMessage());
            order.verify(posts).getPostById(POST);
        }
        verifyNoMoreInteractions(posts);
    }

    @Test
    void zeroRowDeleteReturnsMissingBeforeDeletingImages() {
        var error = assertThrows(IllegalArgumentException.class, () -> service.deletePost(HOST, POST));

        assertEquals("게시글을 찾을 수 없습니다.", error.getMessage());
        var order = inOrder(posts);
        order.verify(posts).getPostById(POST);
        order.verify(posts).deletePost(POST);
        verifyNoMoreInteractions(posts);
    }

    @Test
    void missingBoardDisallowsModeration() {
        when(boards.findBoardById(BOARD)).thenReturn(null);

        var error = assertThrows(IllegalArgumentException.class, () -> service.deletePost(HOST, POST));

        assertEquals("게시글 작성자 또는 게시판 관리자만 삭제할 수 있습니다.", error.getMessage());
        inOrder(posts).verify(posts).getPostById(POST);
        verifyNoMoreInteractions(posts);
    }
}
