/*
 * Copyright 2017 LINE Corporation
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

import static com.linecorp.centraldogma.internal.Util.unsafeCast;
import static java.util.Objects.requireNonNull;

import java.time.Instant;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;

import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandType;
import com.linecorp.centraldogma.server.command.ForcePushCommand;
import com.linecorp.centraldogma.server.command.NormalizingPushCommand;

public final class ReplicationLog<T> {

    private final int replicaId;
    private final Command<T> command;
    private final T result;
    /**
     * The time when this log was created by the replica that executed the command, or {@code null} if
     * this log was written by an older version which did not record the creation time.
     */
    @Nullable
    private final Instant createdAt;

    @JsonCreator
    static <T> ReplicationLog<T> deserialize(
            @JsonProperty("replicaId") @Nullable Integer replicaId,
            @JsonProperty("command") Command<T> command,
            @JsonProperty("result") JsonNode result,
            @JsonProperty("createdAt") @Nullable Instant createdAt) throws JsonProcessingException {
        return new ReplicationLog<>(requireNonNull(replicaId, "replicaId"),
                                    command, deserializeResult(result, command), createdAt);
    }

    @Nullable
    private static <T> T deserializeResult(
            JsonNode result, Command<T> command) throws JsonProcessingException {

        requireNonNull(command, "command");

        // Convert null node to the real null.
        if (result != null && result.isNull()) {
            result = null;
        }

        final Class<T> resultType;
        if (command.type() == CommandType.FORCE_PUSH) {
            resultType = unsafeCast(((ForcePushCommand<?>) command).delegate().type().resultType());
        } else {
            resultType = unsafeCast(command.type().resultType());
        }
        if (resultType == Void.class) {
            if (result != null) {
                rejectIncompatibleResult(result, Void.class);
            }

            return null;
        }

        assert result != null;
        return Jackson.treeToValue(result, resultType);
    }

    ReplicationLog(int replicaId, Command<T> command, @Nullable T result, @Nullable Instant createdAt) {
        this.replicaId = replicaId;
        assert !(command instanceof NormalizingPushCommand)
                : NormalizingPushCommand.class.getSimpleName() + " cannot be replicated.";
        this.command = requireNonNull(command, "command");

        final Class<?> resultType;
        if (command.type() == CommandType.FORCE_PUSH) {
            resultType = ((ForcePushCommand<?>) command).delegate().type().resultType();
        } else {
            resultType = command.type().resultType();
        }
        if (resultType == Void.class) {
            if (result != null) {
                rejectIncompatibleResult(result, Void.class);
            }
        } else {
            requireNonNull(result, "result");
            if (!resultType.isInstance(result)) {
                rejectIncompatibleResult(result, resultType);
            }
        }

        this.result = result;
        this.createdAt = createdAt;
    }

    private static void rejectIncompatibleResult(Object result, Class<?> resultType) {
        throw new IllegalArgumentException("incompatible result: " + result +
                                           " (expected type: " + resultType.getName() + ')');
    }

    @JsonProperty
    public int replicaId() {
        return replicaId;
    }

    @JsonProperty
    public Command<T> command() {
        return command;
    }

    @JsonProperty
    public T result() {
        return result;
    }

    /**
     * Returns the time when this log was created by the replica that executed the command.
     * {@code null} if this log was written by an older version which did not record the creation time.
     */
    @Nullable
    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    public Instant createdAt() {
        return createdAt;
    }

    @Override
    public int hashCode() {
        return replicaId() * 31 + command().hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof ReplicationLog)) {
            return false;
        }

        if (this == obj) {
            return true;
        }

        @SuppressWarnings("unchecked")
        final ReplicationLog<Object> that = (ReplicationLog<Object>) obj;

        return replicaId() == that.replicaId() &&
               Objects.equals(result(), that.result()) &&
               command().equals(that.command()) &&
               Objects.equals(createdAt(), that.createdAt());
    }

    @Override
    public String toString() {
        final StringBuilder buf = new StringBuilder(64);

        buf.append("(replicaId: ");
        buf.append(replicaId());
        buf.append(", command: ");
        buf.append(command());
        buf.append(", result: ");
        buf.append(result());
        if (createdAt != null) {
            buf.append(", createdAt: ");
            buf.append(createdAt);
        }
        buf.append(')');

        return buf.toString();
    }
}
