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

package com.linecorp.centraldogma.server.internal.storage.repository.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PathPatternFilterTest {

    @CsvSource(delimiter = '|', value = {
            "/a/b.json | /a/b.json | true",
            "/a/b.json | a/b.json | true",
            "/a/b.json | /a/b-json | false",
            "/a/b.json | /a/b.json/c | false",
            "/a/b.json | /x/a/b.json | false",
            "/a/b/ | /a/b | true",
            "b.json | /a/b.json | true",
            "b.json | /b.json | true",
            "/x.txt , /a/b.json | /a/b.json | true",
            "/x.txt,/a/*.json | /x.txt | true",
            "/x.txt,/a/*.json | /a/b.json | true",
            "/x.txt,/a/*.json | /a/b.txt | false",
            "/x.txt,/** | /a/b.txt | true"
    })
    @ParameterizedTest
    void matches(String pathPattern, String path, boolean expected) {
        assertThat(PathPatternFilter.of(pathPattern).matches(path)).isEqualTo(expected);
    }

    @CsvSource(delimiter = '|', value = {
            "/** | false | false",
            "**/*.txt | false | false",
            "a.txt | false | false",
            "/.mirror_staging | true | false",
            "/.mirror_staging/** | false | true",
            "/.mirror_staging/m/a.txt | false | true",
            "/**,/.mirror_staging/m/a.txt | false | true",
            "/.mirror_staging/m/a.txt,/** | false | true",
            "/.mirror_staging2/** | false | false"
    })
    @ParameterizedTest
    void stagedFilesOfMirrors(String pathPattern, boolean matchesDirectory, boolean matchesFile) {
        final PathPatternFilter filter = PathPatternFilter.of(pathPattern);
        assertThat(filter.matches("/.mirror_staging")).isEqualTo(matchesDirectory);
        assertThat(filter.matches("/.mirror_staging/m/a.txt")).isEqualTo(matchesFile);
        assertThat(filter.matches(".mirror_staging/m/a.txt")).isEqualTo(matchesFile);
    }

    @Test
    void manyExactPaths() {
        final String pathPattern = IntStream.range(0, 10000).mapToObj(i -> "/dir/" + i + ".txt")
                                            .collect(Collectors.joining(","));
        final PathPatternFilter filter = PathPatternFilter.of(pathPattern);
        assertThat(filter.matchesAll()).isFalse();
        assertThat(filter.toString()).isEqualTo(pathPattern);
        assertThat(filter).isEqualTo(PathPatternFilter.of(pathPattern));
        assertThat(filter.matches("/dir/9999.txt")).isTrue();
        assertThat(filter.matches("/dir/10000.txt")).isFalse();
    }

    @Test
    void emptyPatterns() {
        assertThatThrownBy(() -> PathPatternFilter.of("/"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty path pattern");
        assertThatThrownBy(() -> PathPatternFilter.of(","))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
