package com.sona.api.member.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.StorageException;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class ProfileImageUrlsTest {

    private final DocumentStorage storage = mock(DocumentStorage.class);

    @Test
    void presignsTheKeyUnderTheDocumentPrefixForOneHour() throws Exception {
        when(storage.presignGet("prd/profiles/profile-01.png", Duration.ofHours(1)))
                .thenReturn(Optional.of(URI.create("https://bucket.s3.amazonaws.com/prd/profiles/profile-01.png?sig")));

        assertThat(urls(storage, "prd/").find("profiles/profile-01.png"))
                .contains("https://bucket.s3.amazonaws.com/prd/profiles/profile-01.png?sig");
        verify(storage).presignGet("prd/profiles/profile-01.png", Duration.ofHours(1));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "/profiles/a.png", "../secret.pdf", "profiles\\a.png"})
    void returnsNothingForMissingOrUnsafeKeys(String key) {
        assertThat(urls(storage, "prd/").find(key)).isEmpty();
        verifyNoInteractions(storage);
    }

    @Test
    void returnsNothingWithoutADocumentStorage() {
        assertThat(urls(null, "prd/").find("profiles/profile-01.png")).isEmpty();
    }

    @Test
    void returnsNothingWhenSigningFails() throws Exception {
        when(storage.presignGet(anyString(), any())).thenThrow(new StorageException(FailureReason.FAILED, null));

        assertThat(urls(storage, "prd/").find("profiles/profile-01.png")).isEmpty();
    }

    private static ProfileImageUrls urls(DocumentStorage storage, String prefix) {
        var beans = new StaticListableBeanFactory();
        if (storage != null) {
            beans.addBean("documentStorage", storage);
        }
        return new ProfileImageUrls(beans.getBeanProvider(DocumentStorage.class), prefix);
    }
}
