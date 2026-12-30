// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.server.common.data.Device;
import org.thingsboard.server.common.data.EntityType;
import org.thingsboard.server.common.data.group.EntityGroup;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.data.id.EntityGroupId;
import org.thingsboard.server.common.data.id.EntityId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.dao.cloud.CloudEventService;
import org.thingsboard.server.dao.cloud.CloudSynchronizationManager;
import org.thingsboard.server.dao.device.DeviceService;
import org.thingsboard.server.dao.group.EntityGroupService;
import org.thingsboard.server.gen.edge.v1.EntityGroupUpdateMsg;
import org.thingsboard.server.gen.edge.v1.UpdateMsgType;
import org.thingsboard.server.service.edge.EdgeContextComponent;
import org.thingsboard.server.service.executors.DbCallbackExecutorService;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class EntityGroupCloudProcessorTest {

    private static final int MAX_ENTITIES_IN_FLIGHT = 10;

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
    @Mock
    private CloudEventService cloudEventService;

    private EntityGroupCloudProcessor processor;

    private final ThreadLocal<Boolean> cloudSync = new ThreadLocal<>();
    private final List<GroupLookup> groupLookups = new ArrayList<>();
    private int maxGroupLookupsInFlight;

    @BeforeEach
    public void setUp() {
        processor = new EntityGroupCloudProcessor();
        ReflectionTestUtils.setField(processor, "edgeCtx", edgeCtx);
        ReflectionTestUtils.setField(processor, "dbCallbackExecutorService", dbCallbackExecutorService);
        ReflectionTestUtils.setField(processor, "cloudSynchronizationManager", cloudSynchronizationManager);
        ReflectionTestUtils.setField(processor, "cloudEventService", cloudEventService);
        ReflectionTestUtils.setField(processor, "entityGroupRemovalMaxEntitiesInFlight", MAX_ENTITIES_IN_FLIGHT);
        processor.initEntityRemovalLimiter();
        when(cloudSynchronizationManager.getSync()).thenReturn(cloudSync);
        when(cloudEventService.saveCloudEventAsync(any(), any(), any(), any(), any(), any())).thenReturn(Futures.immediateVoidFuture());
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
    public void testLargeGroupIsRemovedWithBoundedConcurrency() throws Exception {
        List<EntityId> deviceIds = createDeviceIds(1005);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        stubPendingGroupLookups();

        ListenableFuture<Void> result = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        completeGroupLookups(entityId -> List.of(groupAllId, entityGroupId));

        result.get();
        assertThat(groupLookups).hasSize(deviceIds.size());
        assertThat(maxGroupLookupsInFlight).isEqualTo(MAX_ENTITIES_IN_FLIGHT);
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService).deleteEntityGroup(tenantId, entityGroupId);
    }

    @Test
    public void testConcurrencyLimitIsSharedByAllGroupRemovals() throws Exception {
        Map<EntityId, EntityGroupId> groupByDeviceId = stubGroups(5, 30);
        Set<EntityGroupId> groupIds = new HashSet<>(groupByDeviceId.values());
        stubPendingGroupLookups();

        List<ListenableFuture<Void>> results = new ArrayList<>();
        for (EntityGroupId groupId : groupIds) {
            results.add(processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(groupId)));
        }
        assertThat(groupLookups).hasSize(MAX_ENTITIES_IN_FLIGHT);
        completeGroupLookups(deviceId -> List.of(groupAllId, groupByDeviceId.get(deviceId)));

        Futures.allAsList(results).get();
        assertThat(groupLookups).hasSize(groupByDeviceId.size());
        assertThat(maxGroupLookupsInFlight).isEqualTo(MAX_ENTITIES_IN_FLIGHT);
        verify(deviceService, times(groupByDeviceId.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        groupIds.forEach(groupId -> verify(entityGroupService).deleteEntityGroup(tenantId, groupId));
    }

    @Test
    public void testConcurrencyLimitHoldsWhenRemovalsRunOnManyThreads() throws Exception {
        ExecutorService callbackExecutor = Executors.newFixedThreadPool(8);
        ExecutorService lookupExecutor = Executors.newFixedThreadPool(16);
        ExecutorService downlinkExecutor = Executors.newFixedThreadPool(4);
        try {
            doAnswer(invocation -> {
                callbackExecutor.execute(invocation.getArgument(0));
                return null;
            }).when(dbCallbackExecutorService).execute(any(Runnable.class));
            Map<EntityId, EntityGroupId> groupByDeviceId = stubGroups(20, 50);
            Set<EntityGroupId> groupIds = new HashSet<>(groupByDeviceId.values());
            AtomicInteger lookupsInFlight = new AtomicInteger();
            AtomicInteger maxLookupsInFlight = new AtomicInteger();
            when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenAnswer(invocation -> {
                EntityId deviceId = invocation.getArgument(1);
                maxLookupsInFlight.accumulateAndGet(lookupsInFlight.incrementAndGet(), Math::max);
                SettableFuture<List<EntityGroupId>> future = SettableFuture.create();
                lookupExecutor.execute(() -> {
                    try {
                        TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextInt(500));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    lookupsInFlight.decrementAndGet();
                    future.set(List.of(groupAllId, groupByDeviceId.get(deviceId)));
                });
                return future;
            });

            List<ListenableFuture<Void>> results = new ArrayList<>();
            for (EntityGroupId groupId : groupIds) {
                SettableFuture<Void> result = SettableFuture.create();
                results.add(result);
                downlinkExecutor.execute(() -> result.setFuture(processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(groupId))));
            }

            Futures.allAsList(results).get(30, TimeUnit.SECONDS);
            assertThat(maxLookupsInFlight.get()).isLessThanOrEqualTo(MAX_ENTITIES_IN_FLIGHT);
            verify(deviceService, times(groupByDeviceId.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
            groupIds.forEach(groupId -> verify(entityGroupService).deleteEntityGroup(tenantId, groupId));
        } finally {
            callbackExecutor.shutdownNow();
            lookupExecutor.shutdownNow();
            downlinkExecutor.shutdownNow();
        }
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

        ListenableFuture<Void> result = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));

        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class).hasMessageContaining("Failed to remove 2 of 25 entities");
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, never()).deleteEntityGroup(any(), any());
    }

    @Test
    public void testEntityIsRemovedWithCloudSyncFlagSet() {
        List<EntityId> deviceIds = createDeviceIds(3);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));
        List<Boolean> syncFlagsOnDelete = new ArrayList<>();
        doAnswer(invocation -> {
            syncFlagsOnDelete.add(cloudSync.get());
            if (deviceIds.get(1).equals(invocation.getArgument(1))) {
                throw new RuntimeException("HikariPool-1 - Connection is not available");
            }
            return null;
        }).when(deviceService).deleteDevice(eq(tenantId), any(DeviceId.class));

        ListenableFuture<Void> result = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));

        assertThatThrownBy(result::get).isInstanceOf(ExecutionException.class).hasMessageContaining("Failed to remove 1 of 3 entities");
        // the flag stops the edge from sending the delete back to the cloud, and it is cleared after each delete, also after a failed one
        assertThat(syncFlagsOnDelete).containsExactly(true, true, true);
        assertThat(cloudSync.get()).isNull();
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

        processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId)).get();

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

        ListenableFuture<Void> first = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        ListenableFuture<Void> resent = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        assertThat(resent.isDone()).isFalse();

        entityIdsFuture.set(deviceIds);
        first.get();
        resent.get();

        verify(entityGroupService, times(1)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, times(1)).deleteEntityGroup(tenantId, entityGroupId);

        // a later message for the same group starts a new removal
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(List.of()));
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId)).get();
        verify(entityGroupService, times(2)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
    }

    @ParameterizedTest
    @EnumSource(value = UpdateMsgType.class, names = {"ENTITY_CREATED_RPC_MESSAGE", "ENTITY_UPDATED_RPC_MESSAGE"})
    public void testGroupAssignedAgainDuringRemovalIsKept(UpdateMsgType assignMsgType) throws Exception {
        List<EntityId> deviceIds = createDeviceIds(25);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        stubPendingGroupLookups();

        ListenableFuture<Void> removal = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        assertThat(groupLookups).hasSize(MAX_ENTITIES_IN_FLIGHT);
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupAssignedMsg(assignMsgType)).get();
        completeGroupLookups(entityId -> List.of(groupAllId, entityGroupId));

        removal.get();
        // the entities that were in flight are not removed, and the remaining entities are not looked up
        assertThat(groupLookups).hasSize(MAX_ENTITIES_IN_FLIGHT);
        verify(entityGroupService).saveEntityGroup(eq(tenantId), eq(tenantId), any(EntityGroup.class), eq(false));
        verify(deviceService, never()).deleteDevice(any(), any());
        verify(entityGroupService, never()).deleteEntityGroup(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = UpdateMsgType.class, names = {"ENTITY_CREATED_RPC_MESSAGE", "ENTITY_UPDATED_RPC_MESSAGE"})
    public void testGroupAssignedAgainBeforeRemovalStartsIsKept(UpdateMsgType assignMsgType) throws Exception {
        SettableFuture<EntityGroup> entityGroupFuture = SettableFuture.create();
        when(entityGroupService.findEntityGroupByIdAsync(tenantId, entityGroupId)).thenReturn(entityGroupFuture);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(createDeviceIds(3)));
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));

        // unassign and assign of the same group in one downlink pack
        ListenableFuture<Void> removal = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupAssignedMsg(assignMsgType)).get();
        entityGroupFuture.set(new EntityGroup(entityGroupId));

        removal.get();
        verify(deviceService, never()).deleteDevice(any(), any());
        verify(entityGroupService, never()).deleteEntityGroup(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = UpdateMsgType.class, names = {"ENTITY_CREATED_RPC_MESSAGE", "ENTITY_UPDATED_RPC_MESSAGE"})
    public void testRemovalAfterAssignDoesNotJoinTheStaleRemoval(UpdateMsgType assignMsgType) throws Exception {
        List<EntityId> deviceIds = createDeviceIds(3);
        SettableFuture<List<EntityId>> entityIdsFuture = SettableFuture.create();
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(entityIdsFuture);
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenReturn(Futures.immediateFuture(List.of(groupAllId, entityGroupId)));

        // unassign, assign and unassign of the same group in one downlink pack
        ListenableFuture<Void> staleRemoval = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupAssignedMsg(assignMsgType)).get();
        ListenableFuture<Void> removal = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        entityIdsFuture.set(deviceIds);

        staleRemoval.get();
        removal.get();
        // the stale removal removes nothing, the later removal runs after it and removes the entities and the group
        verify(entityGroupService, times(2)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, times(1)).deleteEntityGroup(tenantId, entityGroupId);
    }

    @ParameterizedTest
    @EnumSource(value = UpdateMsgType.class, names = {"ENTITY_CREATED_RPC_MESSAGE", "ENTITY_UPDATED_RPC_MESSAGE"})
    public void testRemovalAfterAssignStartsWhenTheStaleRemovalCompletes(UpdateMsgType assignMsgType) throws Exception {
        List<EntityId> deviceIds = createDeviceIds(25);
        when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        stubPendingGroupLookups();

        ListenableFuture<Void> staleRemoval = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));
        assertThat(groupLookups).hasSize(MAX_ENTITIES_IN_FLIGHT);
        processor.processEntityGroupMsgFromCloud(tenantId, createGroupAssignedMsg(assignMsgType)).get();
        ListenableFuture<Void> removal = processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId));

        verify(entityGroupService, times(1)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
        assertThat(groupLookups).hasSize(MAX_ENTITIES_IN_FLIGHT);

        completeGroupLookups(entityId -> List.of(groupAllId, entityGroupId));
        staleRemoval.get();
        removal.get();
        verify(entityGroupService, times(2)).findAllEntityIdsAsync(eq(tenantId), eq(entityGroupId), any());
        verify(deviceService, times(deviceIds.size())).deleteDevice(eq(tenantId), any(DeviceId.class));
        verify(entityGroupService, times(1)).deleteEntityGroup(tenantId, entityGroupId);
    }

    @Test
    public void testGroupThatIsNotFoundIsNotRemoved() throws Exception {
        when(entityGroupService.findEntityGroupByIdAsync(tenantId, entityGroupId)).thenReturn(Futures.immediateFuture(null));

        processor.processEntityGroupMsgFromCloud(tenantId, createGroupDeletedMsg(entityGroupId)).get();

        verify(entityGroupService, never()).findAllEntityIdsAsync(any(), any(), any());
        verify(entityGroupService, never()).deleteEntityGroup(any(), any());
    }

    private Map<EntityId, EntityGroupId> stubGroups(int groups, int devicesPerGroup) {
        Map<EntityId, EntityGroupId> groupByDeviceId = new LinkedHashMap<>();
        for (int i = 0; i < groups; i++) {
            EntityGroupId groupId = new EntityGroupId(UUID.randomUUID());
            List<EntityId> deviceIds = createDeviceIds(devicesPerGroup);
            deviceIds.forEach(deviceId -> groupByDeviceId.put(deviceId, groupId));
            when(entityGroupService.findEntityGroupByIdAsync(tenantId, groupId)).thenReturn(Futures.immediateFuture(new EntityGroup(groupId)));
            when(entityGroupService.findAllEntityIdsAsync(eq(tenantId), eq(groupId), any())).thenReturn(Futures.immediateFuture(deviceIds));
        }
        return groupByDeviceId;
    }

    private void stubPendingGroupLookups() {
        when(entityGroupService.findEntityGroupsForEntityAsync(eq(tenantId), any())).thenAnswer(invocation -> {
            SettableFuture<List<EntityGroupId>> future = SettableFuture.create();
            groupLookups.add(new GroupLookup(invocation.getArgument(1), future));
            int inFlight = (int) groupLookups.stream().filter(lookup -> !lookup.future().isDone()).count();
            maxGroupLookupsInFlight = Math.max(maxGroupLookupsInFlight, inFlight);
            return future;
        });
    }

    // Completes the lookups one at a time, including the ones that start while the earlier ones complete
    private void completeGroupLookups(Function<EntityId, List<EntityGroupId>> groupsForEntity) {
        for (int i = 0; i < groupLookups.size(); i++) {
            GroupLookup lookup = groupLookups.get(i);
            if (!lookup.future().isDone()) {
                lookup.future().set(groupsForEntity.apply(lookup.entityId()));
            }
        }
    }

    private EntityGroupUpdateMsg createGroupDeletedMsg(EntityGroupId groupId) {
        return EntityGroupUpdateMsg.newBuilder()
                .setMsgType(UpdateMsgType.ENTITY_DELETED_RPC_MESSAGE)
                .setIdMSB(groupId.getId().getMostSignificantBits())
                .setIdLSB(groupId.getId().getLeastSignificantBits())
                .setName("Group-A")
                .build();
    }

    private EntityGroupUpdateMsg createGroupAssignedMsg(UpdateMsgType msgType) {
        EntityGroup entityGroup = new EntityGroup(entityGroupId);
        entityGroup.setName("Group-A");
        entityGroup.setType(EntityType.DEVICE);
        entityGroup.setOwnerId(tenantId);
        return EntityGroupUpdateMsg.newBuilder()
                .setMsgType(msgType)
                .setIdMSB(entityGroupId.getId().getMostSignificantBits())
                .setIdLSB(entityGroupId.getId().getLeastSignificantBits())
                .setName("Group-A")
                .setEntity(JacksonUtil.toString(entityGroup))
                .build();
    }

    private List<EntityId> createDeviceIds(int count) {
        List<EntityId> deviceIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            deviceIds.add(new DeviceId(UUID.randomUUID()));
        }
        return deviceIds;
    }

    private record GroupLookup(EntityId entityId, SettableFuture<List<EntityGroupId>> future) {
    }

}
