package com.example.demo.integration;

import com.example.demo.dto.chat.ChatMessageRequest;
import com.example.demo.integration.support.MySqlTestDatabase;
import com.example.demo.mapper.ChatMessageMapper;
import com.example.demo.mapper.ChatRoomMapper;
import com.example.demo.mapper.Market.ProductMapper;
import com.example.demo.mapper.Market.ProductRequestMapper;
import com.example.demo.mapper.UserMapper;
import com.example.demo.model.chat.ChatMessage;
import com.example.demo.service.ChatMessageService;
import com.example.demo.service.FileStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@Tag("mysql")
@DisplayName("채팅 메시지 동시 저장")
class ChatMessageConcurrencyIntegrationTest {

    private static final String SELLER = "host@r03.example.test";
    private static final String REQUESTER = "member@r03.example.test";
    private static final int ROOM = 301;

    private MySqlTestDatabase database;

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        database.seedFixture();
        database.jdbc().update("""
                INSERT INTO Products
                    (id, product_code, title, description, price, email, category_id, hobby_id,
                     transaction_type, registration_type, max_participants, current_participants, days)
                VALUES (101, 'chat-product', 'chat product', 'chat fixture', 1000, ?, 10, 20, '대면', '판매', 2, 0, 'MON')
                """, SELLER);
        database.jdbc().update(
                "INSERT INTO chatrooms (chatroom_id, chatname, product_id, request_email) VALUES (?, 'chat', 101, ?)",
                ROOM, REQUESTER);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (database != null) database.close();
    }

    @Test
    @DisplayName("같은 방에서 두 사람이 동시에 보내도 교착 없이 두 건 모두 저장된다")
    void concurrentSendersInSameRoom_bothMessagesAreStored() throws Exception {
        ChatMessageMapper realMapper = database.sqlSession().getMapper(ChatMessageMapper.class);
        ChatMessageMapper messageMapper = mock(ChatMessageMapper.class, delegatesTo(realMapper));
        CountDownLatch bothInserted = new CountDownLatch(2);
        doAnswer(invocation -> {
            ChatMessage message = invocation.getArgument(0);
            // 두 전송이 겹치지 않아도 순서가 되돌아가면 실패하도록, 같은 트랜잭션에서 방이 이미 갱신됐는지 본다.
            assertEquals(message.getContent(), lastMessageInCurrentTransaction(),
                    "방 갱신이 메시지 INSERT보다 먼저 실행돼야 한다");
            realMapper.saveChatMessage(message);
            // INSERT가 방 갱신보다 먼저면 둘 다 여기까지 와서 방 행의 공유 잠금을 함께 쥔다.
            // 방 갱신이 먼저면 한쪽만 도착하므로 기다리다 그대로 진행한다.
            bothInserted.countDown();
            bothInserted.await(1, TimeUnit.SECONDS);
            return null;
        }).when(messageMapper).saveChatMessage(any());
        ChatMessageService service = transactional(messageMapper);

        ExecutorService senders = Executors.newFixedThreadPool(2);
        try {
            Future<ChatMessage> seller = senders.submit(() -> service.sendMessage(SELLER, text("from-seller")));
            Future<ChatMessage> requester = senders.submit(() -> service.sendMessage(REQUESTER, text("from-requester")));
            seller.get(20, TimeUnit.SECONDS);
            requester.get(20, TimeUnit.SECONDS);
        } finally {
            senders.shutdownNow();
        }

        List<String> stored = database.jdbc().queryForList(
                "SELECT content FROM messages WHERE chatroom_id = ? ORDER BY message_id", String.class, ROOM);
        assertEquals(2, stored.size());
        assertEquals(stored.get(1), database.jdbc().queryForObject(
                "SELECT last_message FROM chatrooms WHERE chatroom_id = ?", String.class, ROOM));
    }

    @Test
    @DisplayName("메시지 저장이 실패하면 먼저 갱신한 방 정보도 되돌린다")
    void failedInsert_rollsBackRoomUpdate() {
        ChatMessageMapper messageMapper = mock(ChatMessageMapper.class);
        doAnswer(invocation -> {
            assertEquals("lost", lastMessageInCurrentTransaction());
            throw new IllegalStateException("insert failed");
        }).when(messageMapper).saveChatMessage(any());
        ChatMessageService service = transactional(messageMapper);

        assertThrows(IllegalStateException.class, () -> service.sendMessage(SELLER, text("lost")));

        assertNull(database.jdbc().queryForObject(
                "SELECT last_message FROM chatrooms WHERE chatroom_id = ?", String.class, ROOM));
    }

    private String lastMessageInCurrentTransaction() {
        return database.sqlSession().getMapper(ChatRoomMapper.class)
                .findChatRoomById(ROOM, SELLER).getLastMessage();
    }

    private ChatMessageRequest text(String content) {
        ChatMessageRequest request = new ChatMessageRequest();
        request.setChatroomId(ROOM);
        request.setContent(content);
        request.setMessageType("TEXT");
        return request;
    }

    @SuppressWarnings("unchecked")
    private ChatMessageService transactional(ChatMessageMapper messageMapper) {
        ChatMessageService target = new ChatMessageService(
                messageMapper,
                database.sqlSession().getMapper(ChatRoomMapper.class),
                database.sqlSession().getMapper(ProductMapper.class),
                database.sqlSession().getMapper(ProductRequestMapper.class),
                database.sqlSession().getMapper(UserMapper.class),
                mock(RedisTemplate.class), mock(FileStorageService.class), new ChannelTopic("chat"));
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(
                new DataSourceTransactionManager(database.dataSource()),
                new AnnotationTransactionAttributeSource()));
        return (ChatMessageService) proxy.getProxy();
    }
}
