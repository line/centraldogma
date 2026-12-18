/*
 * Copyright 2020 LINE Corporation
 *
 * LINE Corporation licenses this file to you under the Apache License,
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

package com.linecorp.centraldogma.server.internal.replication;

import static com.linecorp.centraldogma.testing.internal.TestUtil.assertJsonConversion;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.PushAsIsCommand;

class ReplicationLogTest {

    private static final Author AUTHOR = new Author("foo", "bar@baz.com");

    @Test
    void testJsonConversion() {
        assertJsonConversion(new ReplicationLog<>(1, Command.createProject(1234L, AUTHOR, "foo"), null,
                                                     null),
                             '{' +
                             "  \"replicaId\": 1," +
                             "  \"command\": {" +
                             "    \"type\": \"CREATE_PROJECT\"," +
                             "    \"projectName\": \"foo\"," +
                             "    \"timestamp\": 1234," +
                             "    \"author\": {" +
                             "      \"name\": \"foo\"," +
                             "      \"email\": \"bar@baz.com\"" +
                             "    }" +
                             "  }," +
                             "  \"result\": null" +
                             '}');

        final ImmutableList<Change<?>> changes = ImmutableList.of(
                Change.ofTextUpsert("/result.txt", "too soon to tell"));
        final Command<Revision> push = Command.push(
                1234L, new Author("Sedol Lee", "sedol@lee.com"), "foo", "bar", new Revision(42),
                "4:1", "L-L-L-W-L", Markup.PLAINTEXT, changes);
        final PushAsIsCommand pushAsIs = (PushAsIsCommand) push;

        assertJsonConversion(new ReplicationLog<>(2, pushAsIs, new Revision(43), null),
                             '{' +
                             "  \"replicaId\": 2," +
                             "  \"command\": {" +
                             "    \"type\": \"PUSH\"," +
                             "    \"projectName\": \"foo\"," +
                             "    \"repositoryName\": \"bar\"," +
                             "    \"baseRevision\": 42," +
                             "    \"timestamp\": 1234," +
                             "    \"author\": {" +
                             "      \"name\": \"Sedol Lee\"," +
                             "      \"email\": \"sedol@lee.com\"" +
                             "    }," +
                             "    \"summary\": \"4:1\"," +
                             "    \"detail\": \"L-L-L-W-L\"," +
                             "    \"markup\": \"PLAINTEXT\"," +
                             "    \"changes\": [{" +
                             "      \"type\": \"UPSERT_TEXT\"," +
                             "      \"path\": \"/result.txt\"," +
                             "      \"content\": \"too soon to tell\"" +
                             "    }]" +
                             "  }," +
                             "  \"result\": 43" +
                             '}');
    }

    @Test
    void jsonConversionWithCreatedAt() {
        assertJsonConversion(new ReplicationLog<>(1, Command.createProject(1234L, AUTHOR, "foo"), null,
                                                  Instant.ofEpochMilli(1234567L)),
                             '{' +
                             "  \"replicaId\": 1," +
                             "  \"command\": {" +
                             "    \"type\": \"CREATE_PROJECT\"," +
                             "    \"projectName\": \"foo\"," +
                             "    \"timestamp\": 1234," +
                             "    \"author\": {" +
                             "      \"name\": \"foo\"," +
                             "      \"email\": \"bar@baz.com\"" +
                             "    }" +
                             "  }," +
                             "  \"result\": null," +
                             "  \"createdAt\": \"1970-01-01T00:20:34.567Z\"" +
                             '}');
    }

    @Test
    void deserializesLogWithoutCreatedAt() throws Exception {
        // A log written by an older version does not have 'createdAt'.
        final String json = "{\"replicaId\":1,\"command\":{\"type\":\"CREATE_PROJECT\"," +
                            "\"projectName\":\"foo\",\"timestamp\":1234," +
                            "\"author\":{\"name\":\"foo\",\"email\":\"bar@baz.com\"}},\"result\":null}";
        final ReplicationLog<?> log = Jackson.readValue(json, ReplicationLog.class);
        assertThat(log.createdAt()).isNull();
        assertThat(log.command()).isEqualTo(Command.createProject(1234L, AUTHOR, "foo"));
        // 'createdAt' is omitted when it is absent so that the format of the log does not change.
        assertThat(Jackson.writeValueAsString(log)).doesNotContain("createdAt");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void ignoresUnknownPropertiesInReplicationLog(boolean publishUpstreamCommitTag) throws Exception {
        final Command<Revision> command = Command.push(
                1234L, AUTHOR, "project", "repo", new Revision(1), "summary", "detail", Markup.PLAINTEXT,
                publishUpstreamCommitTag ? "0123456789abcdef0123456789abcdef01234567" : null,
                publishUpstreamCommitTag,
                ImmutableList.of(Change.ofTextUpsert("/file.txt", "content")));
        final ReplicationLog<Revision> log = new ReplicationLog<>(1, command, new Revision(2),
                                                                  Instant.ofEpochMilli(5678L));
        final ObjectNode json = Jackson.valueToTree(log);
        json.put("futureLogField", true);
        final ObjectNode commandJson = (ObjectNode) json.get("command");
        commandJson.put("futureCommandField", true);
        ((ObjectNode) commandJson.get("author")).put("futureAuthorField", true);

        assertThat(Jackson.readValue(Jackson.writeValueAsBytes(json), ReplicationLog.class)).isEqualTo(log);
    }

    @Test
    void rejectsUnknownCommandType() {
        final String json = "{\"replicaId\":1,\"command\":{\"type\":\"FUTURE_COMMAND\"},\"result\":null}";
        assertThatThrownBy(() -> Jackson.readValue(json, ReplicationLog.class))
                .isInstanceOf(InvalidTypeIdException.class)
                .hasMessageContaining("FUTURE_COMMAND");
    }
}
