package com.example.demo.service;

import com.example.demo.mapper.UserMapper;
import com.example.demo.mapper.board.BoardMapper;
import com.example.demo.mapper.board.BoardMemberMapper;
import com.example.demo.model.User;
import com.example.demo.model.board.Board;
import com.example.demo.model.board.BoardMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BoardServiceHostChangeTest {
    private static final Long BOARD = 400L;
    private static final long TARGET_ID = 501L;
    private static final String HOST = "host@fixture.test";
    private static final String TARGET = "newHost@fixture.test";
    private static final String REQUESTED_TARGET = "NEWHOST@fixture.test";
    private static final String DENIED = "호스트 변경 권한이 없습니다.";
    private static final String INELIGIBLE = "새 호스트는 현재 활성 멤버여야 합니다.";

    @Mock private BoardMapper boards;
    @Mock private BoardMemberMapper members;
    @Mock private UserMapper users;
    @InjectMocks private BoardService service;

    @BeforeEach
    void setUp() {
        when(boards.findBoardById(BOARD)).thenReturn(Board.builder().hostEmail(HOST).build());
    }

    @Test
    void writesCanonicalHostBeforeLockingMemberAndReturnsReloadedBoard() {
        var newBoard = Board.builder().id(BOARD).hostEmail(TARGET).hostName("New host").build();
        when(boards.findBoardById(BOARD)).thenReturn(Board.builder().hostEmail(HOST).build(), newBoard);
        stubTarget();
        when(boards.changeHost(BOARD, HOST, TARGET)).thenReturn(1);
        when(members.lockActiveHostCandidate(TARGET_ID)).thenReturn(TARGET_ID);
        when(members.findHostRoleChanges(BOARD, HOST, TARGET_ID)).thenReturn(List.of(
                BoardMember.builder().id(TARGET_ID).role("HOST").build(),
                BoardMember.builder().id(502L).role("ADMIN").build(),
                BoardMember.builder().id(503L).role("MEMBER").build()));

        var response = service.changeHost(HOST, BOARD, REQUESTED_TARGET);

        assertEquals(TARGET, response.getHostEmail());
        assertEquals("New host", response.getHostName());
        var ordered = inOrder(boards, members);
        ordered.verify(boards).changeHost(BOARD, HOST, TARGET);
        ordered.verify(members).lockActiveHostCandidate(TARGET_ID);
        ordered.verify(members).findHostRoleChanges(BOARD, HOST, TARGET_ID);
        ordered.verify(members).updateMemberRole(TARGET_ID, "HOST");
        ordered.verify(members).updateMemberRole(502L, "ADMIN");
        ordered.verify(members).updateMemberRole(503L, "MEMBER");
        ordered.verify(boards).findBoardById(BOARD);
    }

    @Test
    void rejectsMissingBoard() {
        when(boards.findBoardById(BOARD)).thenReturn(null);
        assertRejected("존재하지 않는 게시판입니다.", REQUESTED_TARGET);
        verifyNoInteractions(users, members);
    }

    @Test
    void rejectsCallerWhoIsNotTheHost() {
        assertEquals(DENIED, assertThrows(IllegalArgumentException.class,
                () -> service.changeHost(TARGET, BOARD, REQUESTED_TARGET)).getMessage());
        verifyNoInteractions(users, members);
    }

    @Test
    void rejectsUnknownUser() {
        assertRejected("새 호스트 사용자를 찾을 수 없습니다.", REQUESTED_TARGET);
        verifyNoInteractions(members);
    }

    @Test
    void rejectsSelfTransferBeforeMembershipLookup() {
        var current = new User();
        current.setEmail(HOST);
        when(users.findByEmail("HOST@fixture.test")).thenReturn(current);
        assertRejected("이미 게시판 호스트입니다.", "HOST@fixture.test");
        verifyNoInteractions(members);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Withdrawal", "Dormant", "Deactivated"})
    void rejectsInactiveAccountBeforeUpdatingBoard(String accountStatus) {
        stubUser().setAccountStatus(accountStatus);

        assertRejected(INELIGIBLE, REQUESTED_TARGET);

        verify(boards).findBoardById(BOARD);
        verifyNoMoreInteractions(boards);
        verifyNoInteractions(members);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "PENDING")
    void rejectsMissingOrInactiveMembership(String status) {
        stubUser();
        when(members.findMemberByBoardIdAndUserEmail(BOARD, TARGET)).thenReturn(status == null ? null
                : BoardMember.builder().status(status).build());

        assertRejected(INELIGIBLE, REQUESTED_TARGET);
        verify(boards).findBoardById(BOARD);
        verifyNoMoreInteractions(boards);
    }

    @Test
    void rejectsStaleHostBeforeRoleChanges() {
        stubTarget();
        when(boards.changeHost(BOARD, HOST, TARGET)).thenReturn(0);

        assertRejected(DENIED, REQUESTED_TARGET);
        verify(members).findMemberByBoardIdAndUserEmail(BOARD, TARGET);
        verifyNoMoreInteractions(members);
    }

    @Test
    void rejectsCandidateThatBecomesIneligibleBeforeRoleChanges() {
        stubTarget();
        when(boards.changeHost(BOARD, HOST, TARGET)).thenReturn(1);
        when(members.lockActiveHostCandidate(TARGET_ID)).thenReturn(null);

        assertRejected(INELIGIBLE, REQUESTED_TARGET);
        verify(members).findMemberByBoardIdAndUserEmail(BOARD, TARGET);
        verify(members).lockActiveHostCandidate(TARGET_ID);
        verifyNoMoreInteractions(members);
    }

    private void stubTarget() {
        stubUser();
        when(members.findMemberByBoardIdAndUserEmail(BOARD, TARGET))
                .thenReturn(BoardMember.builder().id(TARGET_ID).status("ACTIVE").build());
    }

    private User stubUser() {
        var user = new User();
        user.setEmail(TARGET);
        user.setAccountStatus("Active");
        when(users.findByEmail(REQUESTED_TARGET)).thenReturn(user);
        return user;
    }

    private void assertRejected(String message, String target) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.changeHost(HOST, BOARD, target)).getMessage());
    }
}
