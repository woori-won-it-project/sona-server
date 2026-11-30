package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.Metadata;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.member.domain.Member;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class DocumentRegistrationServiceTest {

    private static final String TERMS_KEY_END = "/terms.pdf";
    private static final String GUIDE_KEY_END = "/product-guide.pdf";

    @Mock
    private DocumentStorage storage;

    @Mock
    private MemberRepository members;

    @Mock
    private ReviewRepository reviews;

    @Mock
    private DocumentRepository documents;

    private final TestTransactionManager transactions = new TestTransactionManager();
    private DocumentRegistrationService service;

    @BeforeEach
    void prepareService() {
        service = new DocumentRegistrationService(storage, members, reviews, documents, transactions, "test/");
    }

    @Test
    void 첫_업로드_실패_시_DB와_삭제를_호출하지_않는다() throws IOException {
        doThrow(new StorageException(FailureReason.ACCESS_DENIED, null))
                .when(storage)
                .put(endsWith(TERMS_KEY_END), anyLong(), anyString(), any());

        assertError(ErrorCode.INTERNAL_ERROR);

        verify(storage, never()).put(endsWith(GUIDE_KEY_END), anyLong(), anyString(), any());
        verify(storage, never()).delete(anyString());
        verifyNoInteractions(members, reviews, documents);
    }

    @ParameterizedTest
    @EnumSource(
            value = FailureReason.class,
            names = {"FAILED", "ALREADY_EXISTS"})
    void 두번째_업로드가_실패하면_확정된_첫_객체만_삭제한다(FailureReason reason) throws IOException {
        allowTermsPut();
        doThrow(new StorageException(reason, null))
                .when(storage)
                .put(endsWith(GUIDE_KEY_END), anyLong(), anyString(), any());

        assertError(ErrorCode.INTERNAL_ERROR);

        verify(storage).delete(endsWith(TERMS_KEY_END));
        verify(storage, never()).delete(endsWith(GUIDE_KEY_END));
        verify(storage, never()).head(anyString());
        verifyNoInteractions(members, reviews, documents);
    }

    @ParameterizedTest
    @EnumSource(HeadResult.class)
    void 두번째_업로드_미확정은_소유_표식이_확인된_객체만_삭제한다(HeadResult result, CapturedOutput output) throws IOException {
        allowTermsPut();
        var marker = new AtomicReference<String>();
        doAnswer(invocation -> {
                    marker.set(invocation.getArgument(2));
                    throw new StorageException(FailureReason.OUTCOME_UNKNOWN, null);
                })
                .when(storage)
                .put(endsWith(GUIDE_KEY_END), anyLong(), anyString(), any());
        when(storage.head(endsWith(GUIDE_KEY_END))).thenAnswer(invocation -> switch (result) {
            case OWNED -> Optional.of(new Metadata(1L, Optional.of(marker.get())));
            case FOREIGN -> Optional.of(new Metadata(1L, Optional.of("someone-else")));
            case ABSENT -> Optional.empty();
            case ACCESS_DENIED -> throw new StorageException(FailureReason.ACCESS_DENIED, null);
        });

        assertError(ErrorCode.INTERNAL_ERROR);

        var order = inOrder(storage);
        order.verify(storage).head(endsWith(GUIDE_KEY_END));
        if (result == HeadResult.OWNED) {
            order.verify(storage).delete(endsWith(GUIDE_KEY_END));
        } else {
            verify(storage, never()).delete(endsWith(GUIDE_KEY_END));
            assertThat(output)
                    .contains(
                            marker.get(),
                            result == HeadResult.ACCESS_DENIED ? "HEAD_ACCESS_DENIED" : "PUT_OWNERSHIP_UNCONFIRMED");
        }
        order.verify(storage).delete(endsWith(TERMS_KEY_END));
        verifyNoInteractions(members, reviews, documents);
    }

    @Test
    void 한_객체_삭제_응답을_잃어도_다른_객체를_정리하고_원인을_보존한다(CapturedOutput output) throws IOException {
        var flushFailure = new IllegalStateException("DB flush failed");
        allowWrites();
        doThrow(flushFailure).when(documents).flush();
        doThrow(new StorageException(FailureReason.OUTCOME_UNKNOWN, null))
                .when(storage)
                .delete(endsWith(GUIDE_KEY_END));

        assertThatThrownBy(this::register).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
            assertThat(failure.getCause()).isSameAs(flushFailure);
        });

        var order = inOrder(documents, storage);
        order.verify(documents).flush();
        order.verify(storage).delete(endsWith(GUIDE_KEY_END));
        order.verify(storage).delete(endsWith(TERMS_KEY_END));
        assertThat(output).contains("DELETE_OUTCOME_UNKNOWN", GUIDE_KEY_END);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 커밋_단계_결과를_확인할_수_없으면_객체를_보존한다(boolean commitErrorReportsRollback, CapturedOutput output) throws IOException {
        allowWrites();
        transactions.commitFailure = commitErrorReportsRollback
                ? new IllegalStateException("connection lost")
                : new TransactionSystemException("commit reply lost");

        assertThatThrownBy(this::register).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
            assertThat(failure.getCause()).isSameAs(transactions.commitFailure);
        });

        verify(storage, never()).delete(anyString());
        verify(storage, never()).head(anyString());
        assertThat(output).contains("DB_COMPLETION_UNCERTAIN", TERMS_KEY_END, GUIDE_KEY_END);
    }

    @Test
    void 이미_시작된_트랜잭션에서는_업로드를_시작하지_않는다() {
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        status -> assertThatThrownBy(this::register).isInstanceOf(IllegalStateException.class));

        verifyNoInteractions(storage, members, reviews, documents);
    }

    private void allowTermsPut() throws IOException {
        doNothing().when(storage).put(endsWith(TERMS_KEY_END), anyLong(), anyString(), any());
    }

    private void allowWrites() {
        when(members.findById(1L)).thenReturn(Optional.of(Member.builder().build()));
        when(reviews.save(any(Review.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(documents.save(any(Document.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    private void assertError(ErrorCode code) {
        assertThatThrownBy(this::register)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }

    private void register() {
        var terms = new PdfUpload("약관.pdf", 1L, () -> new ByteArrayInputStream(new byte[] {1}));
        var guide = new PdfUpload("상품설명서.pdf", 1L, () -> new ByteArrayInputStream(new byte[] {2}));
        service.register(1L, terms, guide);
    }

    private enum HeadResult {
        OWNED,
        FOREIGN,
        ABSENT,
        ACCESS_DENIED
    }

    private static class TestTransactionManager extends AbstractPlatformTransactionManager {
        private RuntimeException commitFailure;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {}

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (commitFailure != null) {
                throw commitFailure;
            }
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {}
    }
}
