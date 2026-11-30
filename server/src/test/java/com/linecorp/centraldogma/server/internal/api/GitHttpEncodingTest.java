/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package com.linecorp.centraldogma.server.internal.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.WebClientBuilder;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestHeadersBuilder;
import com.linecorp.centraldogma.client.CentralDogma;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.server.CentralDogmaBuilder;
import com.linecorp.centraldogma.testing.junit.CentralDogmaExtension;

class GitHttpEncodingTest {

    private static final String LS_REFS = "0014command=ls-refs\n00010009peel\n000csymrefs\n0000";

    @RegisterExtension
    static final CentralDogmaExtension uncompressed = new GitServer(false);

    @RegisterExtension
    static final CentralDogmaExtension gzip = new GitServer(true);

    @ParameterizedTest
    @ValueSource(strings = { "gzip", "br, gzip, deflate", "*" })
    void disabledByDefault(String acceptEncoding) {
        final AggregatedHttpResponse response = lsRefs(uncompressed, acceptEncoding);
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        assertThat(response.contentUtf8()).contains("refs/heads/master");
    }

    @Test
    void apiPathPrefixDoesNotEnableGitCompression() {
        final AggregatedHttpResponse response = uncompressed.httpClient().execute(
                RequestHeaders.builder(HttpMethod.POST, "/api/v1/git-upload-pack")
                              .contentType(MediaType.GIT_UPLOAD_PACK_REQUEST)
                              .set(HttpHeaderNames.GIT_PROTOCOL, "version=2")
                              .set(HttpHeaderNames.ACCEPT_ENCODING, "gzip").build(), LS_REFS)
                .aggregate().join();
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        assertThat(response.contentUtf8()).contains("refs/heads/master");
    }

    @Test
    void explicitlyEnabledGzip() throws IOException {
        final AggregatedHttpResponse plain = lsRefs(gzip, "identity");
        final AggregatedHttpResponse encoded = lsRefs(gzip, "br, gzip, deflate");
        assertThat(encoded.status()).isEqualTo(HttpStatus.OK);
        assertThat(encoded.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(encoded.content().array()))) {
            assertThat(in.readAllBytes()).isEqualTo(plain.content().array());
        }
    }

    @Test
    void compressedFetch() throws IOException {
        final String oid = lsRefs(gzip, "identity").contentUtf8().substring(4, 44);
        final GitHttpService.PacketLineFraming framing = new GitHttpService.PacketLineFraming();
        framing.put("command=fetch");
        framing.delim();
        framing.put("want " + oid);
        framing.put("done");
        framing.flush();
        final AggregatedHttpResponse plain = gzip.httpClient()
                .execute(uploadPackHeaders().build(), framing.toString()).aggregate().join();
        final AggregatedHttpResponse encoded = gzip.httpClient()
                .execute(uploadPackHeaders().set(HttpHeaderNames.ACCEPT_ENCODING, "gzip").build(),
                         framing.toString()).aggregate().join();
        assertThat(encoded.status()).isEqualTo(HttpStatus.OK);
        assertThat(encoded.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(plain.contentUtf8()).startsWith("000dpackfile");
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(encoded.content().array()))) {
            assertThat(in.readAllBytes()).isEqualTo(plain.content().array());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "br", "deflate", "gzip;q=0", "identity" })
    void doesNotUseUnacceptedOrUnconfiguredEncoding(String acceptEncoding) {
        final AggregatedHttpResponse response = lsRefs(gzip, acceptEncoding);
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        assertThat(response.contentUtf8()).contains("refs/heads/master");
    }

    @Test
    void noAcceptEncoding() {
        final AggregatedHttpResponse response = gzip.httpClient()
                .execute(uploadPackHeaders().build(), LS_REFS).aggregate().join();
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        assertThat(response.contentUtf8()).contains("refs/heads/master");
    }

    @Test
    void requestDecompressionStillWorks() throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            out.write(LS_REFS.getBytes(StandardCharsets.UTF_8));
        }
        final AggregatedHttpResponse response = uncompressed.httpClient()
                .execute(uploadPackHeaders().set(HttpHeaderNames.CONTENT_ENCODING, "gzip")
                                            .set(HttpHeaderNames.ACCEPT_ENCODING, "gzip").build(),
                         HttpData.wrap(bytes.toByteArray()))
                .aggregate().join();
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isNull();
        assertThat(response.contentUtf8()).contains("refs/heads/master");
    }

    @Test
    void restCompressionStillWorks() {
        final AggregatedHttpResponse response = uncompressed.httpClient().execute(
                RequestHeaders.of(HttpMethod.GET, "/api/v1/projects/foo/repos/bar/contents/foo.txt",
                                  HttpHeaderNames.ACCEPT_ENCODING, "gzip")).aggregate().join();
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");
    }

    private static AggregatedHttpResponse lsRefs(CentralDogmaExtension server, String acceptEncoding) {
        return server.httpClient().execute(uploadPackHeaders().set(HttpHeaderNames.ACCEPT_ENCODING,
                                                                  acceptEncoding).build(), LS_REFS)
                     .aggregate().join();
    }

    private static RequestHeadersBuilder uploadPackHeaders() {
        return RequestHeaders.builder(HttpMethod.POST, "/foo/bar.git/git-upload-pack")
                             .contentType(MediaType.GIT_UPLOAD_PACK_REQUEST)
                             .set(HttpHeaderNames.GIT_PROTOCOL, "version=2");
    }

    private static final class GitServer extends CentralDogmaExtension {

        private final boolean compress;

        GitServer(boolean compress) {
            super(true);
            this.compress = compress;
        }

        @Override
        protected void configureHttpClient(WebClientBuilder builder) {
            builder.factory(ClientFactory.insecure());
        }

        @Override
        protected void configure(CentralDogmaBuilder builder) {
            if (compress) {
                builder.gitHttpEncodings("gzip");
            }
        }

        @Override
        protected void scaffold(CentralDogma client) {
            client.createProject("foo").join();
            client.createRepository("foo", "bar").join();
            client.forRepo("foo", "bar")
                  .commit("add file", Change.ofTextUpsert("/foo.txt", "hello".repeat(1024))).push().join();
            client.createProject("api").join();
            client.createRepository("api", "v1").join();
            client.forRepo("api", "v1")
                  .commit("add file", Change.ofTextUpsert("/foo.txt", "hello")).push().join();
        }
    }
}
