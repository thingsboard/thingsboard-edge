// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.server.common.data.Device;
import org.thingsboard.server.common.data.group.EntityGroup;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.data.id.EntityGroupId;
import org.thingsboard.server.common.data.id.EntityId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.dao.cloud.CloudSynchronizationManager;
import org.thingsboard.server.dao.device.DeviceService;
import org.thingsboard.server.dao.group.EntityGroupService;
import org.thingsboard.server.gen.edge.v1.EntityGroupUpdateMsg;
import org.thingsboard.server.gen.edge.v1.UpdateMsgType;
import org.thingsboard.server.service.edge.EdgeContextComponent;
import org.thingsboard.server.service.executors.DbCallbackExecutorService;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class EntityGroupCloudProcessorTest {

    private final TenantId tenantId = TenantId.fromUUID(UUID.randomUUID());
    private final EntityGroupId entityGroupId = new EntityGroupId(UUID.randomUUID());
    private final EntityGroupId groupAllId = new EntityGroupId(UUID.randomUUID());
    private final EntityGroupId otherGroupId = new EntityGroupId(UUID.randomUUID());

    @Mock
    private EdgeContextComponent edgeCtx;
    @Mock
    private EntityGroupService entityGroupService;
    @Mock
    private DeviceService deviceService;
    @Mock
    private DbCallbackExecutorService dbCallbackExecutorService;
    @Mock
    private CloudSynchronizationManager cloudSynchronizationManager;

    private EntityGroupCloudProcessor processor;

    @BeforeEach
    public void setUp() {
        processor = new EntityGroupCloudProcessor();
        ReflectionTestUtils.setField(processor, "edgeCtx", edgeCtx);
        ReflectionTestUtils.setField(processor, "dbCallbackExecutorService", dbCallbackExecutorService);
        ReflectionTestUtils.setField(processor, "cloudSynchronizationManager", cloudSynchronizationManager);
        when(cloudSynchronizationManager.getSync()).thenReturn(new ThreadLocal<>());
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(dbCallbackExecutorService).execute(any(Runnable.class));
        when(edgeCtx.getEntityGroupService()).thenReturn(entityGroupService);
        when(edgeCtx.getDeviceService()).thenReturn(deviceService);
        when(entityGroupService.findEntityGroupByIdAsync(tenantId, entityGroupId)).thenReturn(Futures.immediateFuture(new EntityGroup(entityGroupId)));
        when(deviceService.findDeviceById(eq(tenantId), any(DeviceId.class)))
                .thenAnswer(invocation -> new Device((DeviceId) invocation.getArgument(1)));
    }

    @Test
    public void testLargeGroupIsRemovedInBoundedBatches() throws Exception {
        List<EntityId> deviceIds = createDeviceIds(1005);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        List<SettableFuture<List<EntityGroupId>>> inFlight = new ArrayList<>();
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenAnswer(invocation -> {
            SettableFuture<List<EntityGroupId>> future = SettableFuture.create();
            inFlight.add(future);
            return future;
        });

        ListenableFuture<Void> result = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg());

        int maxInFlight = 0;
        while (!inFlight.isEmpty()) {
            maxInFlight = Math.max(maxInFlight, inFlight.size());
            List<SettableFuture<List<EntityGroupId>>> batch = new ArrayList<>(inFlight);
            inFlight.clear();
            batch.forEach(future -> future.set(List.of(groupAllId, entityGroupId)));
        }

        result.get();
        assertThat(maxInFlight).isEqualTo(EntityGroupCloudProcessor.ENTITY_GROUP_REMOVE_BATCH_SIZE);
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService).deleteEntityGroup(tenantId, entityGroupId);
    }

    @Test
    public void testGroupIsKeptAndOtherEntitiesAreRemovedWhenSomeEntitiesFail() {
        List<EntityId> deviceIds = createDeviceIds(25);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));
        Set<EntityId> failingIds = Set.of(deviceIds.get(3), deviceIds.get(17));
        doAnswer(invocation -> {
            if (failingIds.contains(invocation.getArgument(1))) {
                throw new RuntimeException("HikariPool-1 - Connection is not available");
            }
            return null;
        }).when(deviceService).deleteDevice(eq(tenantId), any(DeviceId.class));

        ListenableFuture<Void> result = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg());

        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class).hasMessageContaining("Failed to remove 2 of 25 entities");
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, never()).deleteEntityGroup(any(), any());
    }

    @Test
    public void testEntityThatBelongsToAnotherGroupIsNotRemoved() throws Exception {
        List<EntityId> deviceIds = createDeviceIds(2);
        DeviceId sharedDeviceId = (DeviceId) deviceIds.get(0);
        DeviceId onlyInGroupDeviceId = (DeviceId) deviceIds.get(1);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        when(entityGroupService.findEntityGroupsForEntityAsync(tenantId, sharedDeviceId))
                .thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId, otherGroupId)));
        when(entityGroupService.findEntityGroupsForEntityAsync(tenantId, onlyInGroupDeviceId))
                .thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));

        processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg()).get();

        verify(deviceService, never()).deleteDevice(tenantId, sharedDeviceId);
        verify(deviceService).deleteDevice(tenantId, onlyInGroupDeviceId);
        verify(entityGroupService).deleteEntityGroup(tenantId, entityGroupId);
    }

    @Test
    public void testResentGroupRemovalJoinsTheRemovalInProgress() throws Exception {
        List<EntityId> deviceIds = createDeviceIds(3);
        SettableFuture<List<EntityId>> entityIdsFuture = SettableFuture.create();
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(entityIdsFuture);
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));

        ListenableFuture<Void> first = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg());
        ListenableFuture<Void> resent = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg());
        assertThat(resent.isDone()).isFalse();

        entityIdsFuture.set(deviceIds);
        first.get();
        resent.get();

        verify(entityGroupService, times(1)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, times(1)).deleteEntityGroup(tenantId, entityGroupId);

        // a later message for the same group starts a new removal
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(List.of()));
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg()).get();
        verify(entityGroupService, times(2)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
    }

    private EntityGroupUpdateMsg createGroupDeletedMsg() {
        return EntityGroupUpdateMsg.newBuilder()
                .setMsgType(UpdateMsgType.ENTITY_DELETED_RPC_MESSAGE)
                .setIdMSB(entityGroupId.getId().getMostSignificantBits())
                .setIdLSB(entityGroupId.getId().getLeastSignificantBits())
                .setName("Group-A")
                .build();
    }

    private List<EntityId> createDeviceIds(int count) {
        List<EntityId> deviceIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            deviceIds.add(new DeviceId(UUID.randomUUID()));
        }
        return deviceIds;
    }

}
