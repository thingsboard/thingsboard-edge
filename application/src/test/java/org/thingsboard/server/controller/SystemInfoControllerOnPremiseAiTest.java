// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.controller;

import org.junit.Test;
import org.thingsboard.server.common.data.SystemParams;
import org.thingsboard.server.dao.service.DaoSqlTest;

import static org.assertj.core.api.Assertions.assertThat;

@DaoSqlTest
public class SystemInfoControllerOnPremiseAiTest extends AbstractOnPremiseAiControllerTest {

    @Test
    public void shouldReportAiDisabled_whenEnabledButTokenIsMissing() throws Exception {
        loginTenantAdmin();

        assertThat(doGet("/api/system/params", SystemParams.class).isAiEnabled()).isFalse();
    }

    @Test
    public void shouldReportAiEnabled_whenEnabledAndTokenIsPresent() throws Exception {
        givenSubscriptionProvidesAiToken();
        loginTenantAdmin();

        assertThat(doGet("/api/system/params", SystemParams.class).isAiEnabled()).isTrue();
    }

}
