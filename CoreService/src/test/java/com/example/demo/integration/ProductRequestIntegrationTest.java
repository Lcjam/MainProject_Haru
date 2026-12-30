package com.example.demo.integration;

import com.example.demo.dto.chat.ChatRoomResponse;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.integration.support.MySqlTestDatabase;
import com.example.demo.mapper.ChatMessageMapper;
import com.example.demo.mapper.ChatRoomMapper;
import com.example.demo.mapper.Market.ProductImageMapper;
import com.example.demo.mapper.Market.ProductMapper;
import com.example.demo.mapper.Market.ProductRequestMapper;
import com.example.demo.mapper.Market.TransactionsMapper;
import com.example.demo.mapper.Market.UserLocationMapper;
import com.example.demo.mapper.UserMapper;
import com.example.demo.service.ChatService;
import com.example.demo.service.Market.ImageUploadService;
import com.example.demo.service.Market.ProductService;
import com.example.demo.service.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("mysql")
@DisplayName("상품 신청")
class ProductRequestIntegrationTest {
    private static final String OWNER = "host@r03.example.test";
    private static final String REQUESTER = "member@r03.example.test";
    private static final String OTHER = "outsider@r03.example.test";
    private static final long PRODUCT = 101;

    private MySqlTestDatabase database;
    private ProductMapper products;
    private ProductRequestMapper requests;
    private TransactionsMapper transactions;
    private NotificationService notifications;
    private ProductImageMapper images;
    private final ThreadLocal<String> currentRequester = new ThreadLocal<>();

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        database.seedFixture();
        products = mock(ProductMapper.class, delegatesTo(database.sqlSession().getMapper(ProductMapper.class)));
        requests = mock(ProductRequestMapper.class,
                delegatesTo(database.sqlSession().getMapper(ProductRequestMapper.class)));
        transactions = mock(TransactionsMapper.class,
                delegatesTo(database.sqlSession().getMapper(TransactionsMapper.class)));
        notifications = mock(NotificationService.class);
        images = mock(ProductImageMapper.class);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (database != null) database.close();
    }

    @Test
    @DisplayName("두 사람이 동시에 신청해도 교착 없이 두 건 모두 저장된다")
    void concurrentRequesters_bothRequestsAreStored() throws Exception {
        product(3);
        CountDownLatch bothInserted = new CountDownLatch(2);
        ProductMapper real = database.sqlSession().getMapper(ProductMapper.class);
        doAnswer(invocation -> {
            // 두 신청이 겹치지 않아도 순서가 되돌아가면 실패하도록, 저장하기 직전에 상품 행이 잠겨 있는지 본다.
            assertTrue(productRowIsLocked(), "상품 행을 먼저 잠근 뒤 신청을 저장해야 한다");
            real.insertProductRequest(invocation.getArgument(0), invocation.getArgument(1));
            // 잠그지 않으면 둘 다 여기까지 와서 상품 행의 공유 잠금을 함께 쥔다. 잠그면 한쪽만 오므로 기다리다 진행한다.
            bothInserted.countDown();
            bothInserted.await(1, TimeUnit.SECONDS);
            return null;
        }).when(products).insertProductRequest(anyLong(), anyString());
        List<Integer> ownCommittedWhenNotified = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            // 알림은 신청한 스레드에서 나간다. 그 신청이 이미 커밋돼 다른 연결에서도 보이는지 센다.
            ownCommittedWhenNotified.add(committedRequestWithRoom(currentRequester.get()));
            return null;
        }).when(notifications).sendNotification(any(), any(), any(), any(), any());
        ProductService service = service(chatService());

        List<Integer> statuses = together(() -> apply(service, REQUESTER), () -> apply(service, OTHER));

        assertEquals(List.of(200, 200), statuses);
        assertEquals(2, count("productrequests"));
        assertEquals(2, count("chatrooms"));
        verify(notifications, times(2)).sendNotification(eq(OWNER), anyString(), eq("PRODUCT_REQUEST"), eq(0), eq(PRODUCT));
        assertEquals(List.of(1, 1), ownCommittedWhenNotified, "자기 신청이 커밋된 뒤에 알려야 한다");
    }

    @Test
    @DisplayName("한 사람이 동시에 두 번 신청하면 한 건만 저장되고 다른 요청은 409를 받는다")
    void sameRequesterTwice_storesOnlyOne() throws Exception {
        product(3);
        CountDownLatch bothChecked = new CountDownLatch(2);
        ProductRequestMapper real = database.sqlSession().getMapper(ProductRequestMapper.class);
        doAnswer(invocation -> {
            Long found = real.findRequestId(invocation.getArgument(0), invocation.getArgument(1));
            // 잠그지 않으면 둘 다 "신청한 적 없음"을 본 다음 저장하게 된다. 잠그면 한쪽만 와서 기다리다 진행한다.
            bothChecked.countDown();
            bothChecked.await(1, TimeUnit.SECONDS);
            return found;
        }).when(requests).findRequestId(anyLong(), anyString());
        ProductService service = service(chatService());

        List<Integer> statuses = together(() -> apply(service, REQUESTER), () -> apply(service, REQUESTER));

        assertEquals(List.of(200, 409), statuses.stream().sorted().toList());
        assertEquals(1, count("productrequests"));
        assertEquals(1, count("chatrooms"));
        verify(notifications, times(1)).sendNotification(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("마감된 상품은 이유를 알리고 신청을 저장하지 않는다")
    void closedProduct_isRejectedWithoutSaving() {
        product(1);
        database.jdbc().update("UPDATE Products SET is_visible = FALSE WHERE id = ?", PRODUCT);
        ProductService service = service(chatService());

        assertClosed(assertThrows(RuntimeException.class, () -> apply(service, OTHER)));
        assertNothingSaved();
    }

    @Test
    @DisplayName("모집 중으로 표시돼 있어도 승인된 인원이 정원이면 신청을 받지 않는다")
    void fullProductStillMarkedVisible_isRejected() {
        product(1);
        database.jdbc().update(
                "INSERT INTO productrequests (product_id, requester_email, approval_status) VALUES (?, ?, '승인')",
                PRODUCT, REQUESTER);
        ProductService service = service(chatService());

        assertClosed(assertThrows(RuntimeException.class, () -> apply(service, OTHER)));
        assertEquals(1, count("productrequests"));
        assertEquals(0, count("chatrooms"));
        verify(notifications, never()).sendNotification(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("등록자는 자기 상품에 신청할 수 없다")
    void ownProduct_isForbidden() {
        product(3);
        ProductService service = service(chatService());

        assertThrows(ForbiddenException.class, () -> apply(service, OWNER));
        assertNothingSaved();
    }

    @Test
    @DisplayName("채팅방을 만들지 못하면 신청도 되돌리고 알림을 보내지 않는다")
    void chatRoomFailure_rollsBackRequestAndSkipsNotification() {
        product(3);
        ChatService failing = mock(ChatService.class);
        when(failing.createOrGetChatRoom(any(), any()))
                .thenReturn(ChatRoomResponse.builder().success(false).message("forced").build());
        ProductService service = service(failing);

        assertThrows(IllegalStateException.class, () -> apply(service, REQUESTER));
        verify(products).insertProductRequest(PRODUCT, REQUESTER);
        assertNothingSaved();
    }

    @Test
    @DisplayName("채팅방을 만든 뒤에 실패해도 신청과 채팅방을 되돌리고 알림을 보내지 않는다")
    void failureAfterChatRoom_rollsBackBothAndSkipsNotification() {
        product(3);
        IllegalStateException forced = new IllegalStateException("forced");
        // 응답을 만드는 마지막 단계다. 채팅방 저장과 알림 예약이 끝난 뒤에 실패한다.
        when(images.findByProductId(PRODUCT)).thenAnswer(invocation -> {
            assertEquals(1, count("chatrooms"), "채팅방을 만든 뒤에 실패시켜야 한다");
            throw forced;
        });
        ProductService service = service(chatService());

        assertSame(forced, assertThrows(IllegalStateException.class, () -> apply(service, REQUESTER)));
        assertNothingSaved();
    }

    @Test
    @DisplayName("마지막 자리를 승인하는 동안 들어온 신청은 기다렸다가 마감으로 거부된다")
    void requestDuringLastApproval_waitsThenSeesClosed() throws Exception {
        product(1);
        database.jdbc().update("INSERT INTO productrequests (id, product_id, requester_email) VALUES (201, ?, ?)",
                PRODUCT, REQUESTER);
        // 공개 여부를 바꾸지 않아 승인 인원만으로 마감을 판단하게 한다. 잠그기 전에 읽은 옛 값을 쓰면 여기서 드러난다.
        doNothing().when(products).updateProductVisibility(anyLong());
        Thread approver = Thread.currentThread();
        CountDownLatch requestReachedLock = new CountDownLatch(1);
        ProductMapper realProducts = database.sqlSession().getMapper(ProductMapper.class);
        doAnswer(invocation -> {
            if (Thread.currentThread() != approver) requestReachedLock.countDown();
            return realProducts.findByIdForUpdate(invocation.getArgument(0));
        }).when(products).findByIdForUpdate(anyLong());
        ProductService service = service(chatService());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            TransactionsMapper real = database.sqlSession().getMapper(TransactionsMapper.class);
            Future<?>[] request = new Future<?>[1];
            doAnswer(invocation -> {
                request[0] = executor.submit(() -> apply(service, OTHER));
                assertTrue(requestReachedLock.await(10, TimeUnit.SECONDS), "신청이 상품 행을 잠그려고 해야 한다");
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> request[0].get(500, TimeUnit.MILLISECONDS), "승인이 끝날 때까지 기다려야 한다");
                real.insertTransaction(invocation.getArgument(0));
                return null;
            }).when(transactions).insertTransaction(any());

            service.approveProductRequest(OWNER, PRODUCT, 201L);

            assertClosed(assertThrows(ExecutionException.class,
                    () -> request[0].get(20, TimeUnit.SECONDS)).getCause());
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, count("productrequests"));
        assertEquals(0, count("chatrooms"));
        verify(notifications, never()).sendNotification(eq(OWNER), any(), any(), any(), any());
    }

    private static void assertClosed(Throwable thrown) {
        assertInstanceOf(IllegalArgumentException.class, thrown);
        assertEquals("모집이 끝난 상품입니다.", thrown.getMessage());
    }

    private void assertNothingSaved() {
        assertEquals(0, count("productrequests"));
        assertEquals(0, count("chatrooms"));
        verify(notifications, never()).sendNotification(any(), any(), any(), any(), any());
    }

    private int apply(ProductService service, String requester) {
        currentRequester.set(requester);
        return service.createProductRequestWithChatAndNotification(requester, PRODUCT).getStatusCode().value();
    }

    private static List<Integer> together(java.util.concurrent.Callable<Integer> first,
                                          java.util.concurrent.Callable<Integer> second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> one = executor.submit(first);
            Future<Integer> two = executor.submit(second);
            return List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /** 다른 연결에서 기다리지 않고 잠가 본다. 이미 잠겨 있으면 MySQL이 3572 오류를 준다. */
    private boolean productRowIsLocked() throws SQLException {
        try (Connection other = database.dataSource().getConnection(); Statement statement = other.createStatement()) {
            statement.executeQuery("SELECT id FROM Products WHERE id = " + PRODUCT + " FOR UPDATE NOWAIT");
            return false;
        } catch (SQLException exception) {
            if (exception.getErrorCode() == 3572) return true;
            throw exception;
        }
    }

    /** 트랜잭션에 묶이지 않은 새 연결로 센다. 커밋되지 않은 행은 보이지 않는다. */
    private int committedRequestWithRoom(String requester) throws SQLException {
        try (Connection other = database.dataSource().getConnection();
             PreparedStatement statement = other.prepareStatement("""
                     SELECT COUNT(*) FROM productrequests r
                     JOIN chatrooms c ON c.product_id = r.product_id AND c.request_email = r.requester_email
                     WHERE r.product_id = ? AND r.requester_email = ?
                     """)) {
            statement.setLong(1, PRODUCT);
            statement.setString(2, requester);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private void product(int maximum) {
        database.jdbc().update("""
                INSERT INTO Products
                    (id, product_code, title, description, price, email, category_id, hobby_id,
                     transaction_type, registration_type, max_participants, current_participants, days)
                VALUES (?, 'request-product', 'request product', 'fixture', 1000, ?, 10, 20, '대면', '판매', ?, 0, 'MON')
                """, PRODUCT, OWNER, maximum);
    }

    private int count(String table) {
        return database.jdbc().queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE product_id = ?", Integer.class, PRODUCT);
    }

    private ChatService chatService() {
        return new ChatService(
                database.sqlSession().getMapper(ChatRoomMapper.class),
                database.sqlSession().getMapper(ChatMessageMapper.class),
                database.sqlSession().getMapper(ProductMapper.class),
                database.sqlSession().getMapper(UserMapper.class),
                database.sqlSession().getMapper(ProductImageMapper.class),
                database.sqlSession().getMapper(ProductRequestMapper.class));
    }

    private ProductService service(ChatService chatService) {
        ProductService target = new ProductService(products, requests,
                database.sqlSession().getMapper(ChatRoomMapper.class), images, notifications,
                mock(ImageUploadService.class), chatService, transactions, mock(UserLocationMapper.class),
                new ObjectMapper());
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(database.dataSource()),
                new AnnotationTransactionAttributeSource()));
        return (ProductService) proxy.getProxy();
    }
}
