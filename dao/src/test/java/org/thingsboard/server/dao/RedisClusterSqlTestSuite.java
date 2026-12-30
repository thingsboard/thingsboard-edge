// SPDX-FileCopyrightText: Copyright The ThingsBoard Authors
// SPDX-FileCopyrightText: Modifications Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: Apache-2.0 AND BUSL-1.1
package org.thingsboard.server.dao;

import org.junit.extensions.cpsuite.ClasspathSuite;
import org.junit.extensions.cpsuite.ClasspathSuite.ClassnameFilters;
import org.junit.runner.RunWith;

@RunWith(ClasspathSuite.class)
@ClassnameFilters(
        //All the same tests using ValKey instead of caffeine.
        {
                "org.thingsboard.server.dao.service.*ServiceSqlTest",
                "!org.thingsboard.server.dao.service.*Citus.*" // edge-only: Citus is not supported on Edge
        }
)
public class RedisClusterSqlTestSuite extends AbstractRedisClusterContainer {

}
