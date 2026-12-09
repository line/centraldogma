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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.linecorp.centraldogma.server.internal.api.sysadmin;

import static com.google.common.base.Preconditions.checkArgument;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class AppIdentityUpdateRequest {
    @Nullable
    private final Status status;
    @Nullable
    private final Boolean allowGuestAccess;

    @JsonCreator
    public AppIdentityUpdateRequest(@JsonProperty("status") @Nullable Status status,
                                    @JsonProperty("allowGuestAccess") @Nullable Boolean allowGuestAccess) {
        checkArgument((status == null) != (allowGuestAccess == null),
                      "Specify exactly one of 'status' or 'allowGuestAccess'.");
        this.status = status;
        this.allowGuestAccess = allowGuestAccess;
    }

    @Nullable
    @JsonProperty
    Status status() {
        return status;
    }

    @Nullable
    @JsonProperty
    Boolean allowGuestAccess() {
        return allowGuestAccess;
    }

    public enum Status {
        @JsonProperty("active")
        ACTIVE,
        @JsonProperty("inactive")
        INACTIVE;

        @JsonCreator
        static Status of(String status) {
            switch (status) {
                case "active":
                    return ACTIVE;
                case "inactive":
                    return INACTIVE;
                default:
                    throw new IllegalArgumentException("Unknown app identity status: " + status);
            }
        }
    }
}
