// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.server.common.data.Dashboard;
import org.thingsboard.server.common.data.Device;
import org.thingsboard.server.common.data.EdgeUtils;
import org.thingsboard.server.common.data.EntityView;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.asset.Asset;
import org.thingsboard.server.common.data.cloud.CloudEvent;
import org.thingsboard.server.common.data.cloud.CloudEventType;
import org.thingsboard.server.common.data.edge.EdgeEventActionType;
import org.thingsboard.server.common.data.group.EntityGroup;
import org.thingsboard.server.common.data.id.AssetId;
import org.thingsboard.server.common.data.id.DashboardId;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.data.id.EntityGroupId;
import org.thingsboard.server.common.data.id.EntityId;
import org.thingsboard.server.common.data.id.EntityIdFactory;
import org.thingsboard.server.common.data.id.EntityViewId;
import org.thingsboard.server.common.data.id.TenantId;
import org.thingsboard.server.common.data.id.UserId;
import org.thingsboard.server.common.data.page.TimePageLink;
import org.thingsboard.server.gen.edge.v1.EntityGroupRequestMsg;
import org.thingsboard.server.gen.edge.v1.EntityGroupUpdateMsg;
import org.thingsboard.server.gen.edge.v1.UpdateMsgType;
import org.thingsboard.server.gen.edge.v1.UplinkMsg;
import org.thingsboard.server.service.edge.rpc.processor.BaseEdgeProcessor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Component
@Slf4j
public class EntityGroupCloudProcessor extends BaseEdgeProcessor {

    // The limit is shared by the removals of all entity groups: unassigning many groups at once must not exhaust the DB connection pool
    @Value("${cloud.entity_group_removal_max_entities_in_flight:10}")
    private int entityGroupRemovalMaxEntitiesInFlight;

    private final ConcurrentMap<EntityGroupId, EntityGroupRemoval> entityGroupRemovalsInProgress = new ConcurrentHashMap<>();
    private ConcurrencyLimiter entityRemovalLimiter;

    private final Lock entityGroupAssignmentLock = new ReentrantLock();

    @PostConstruct
    public void initEntityRemovalLimiter() {
        entityRemovalLimiter = new ConcurrencyLimiter(entityGroupRemovalMaxEntitiesInFlight);
    }

    public ListenableFuture<Void> processEntityGroupMsgFromCloud(TenantId tenantId, EntityGroupUpdateMsg entityGroupUpdateMsg) {
        EntityGroupId entityGroupId = new EntityGroupId(new UUID(entityGroupUpdateMsg.getIdMSB(), entityGroupUpdateMsg.getIdLSB()));
        List<ListenableFuture<Void>> futures = new ArrayList<>();
        EntityGroup entityGroup = null;
        if (UpdateMsgType.ENTITY_CREATED_RPC_MESSAGE.equals(entityGroupUpdateMsg.getMsgType()) ||
                UpdateMsgType.ENTITY_UPDATED_RPC_MESSAGE.equals(entityGroupUpdateMsg.getMsgType())) {
            entityGroup = JacksonUtil.fromString(entityGroupUpdateMsg.getEntity(), EntityGroup.class, true);
            if (entityGroup == null) {
                throw new RuntimeException("[{" + tenantId + "}] entityGroupUpdateMsg {" + entityGroupUpdateMsg + "} cannot be converted to entity group");
            }
        }
        boolean edgeGroupAll = EdgeUtils.isEdgeGroupAll(entityGroupUpdateMsg.getName());
        if (!edgeGroupAll) {
            switch (entityGroupUpdateMsg.getMsgType()) {
                case ENTITY_CREATED_RPC_MESSAGE:
                case ENTITY_UPDATED_RPC_MESSAGE:
                    entityGroupAssignmentLock.lock();
                    try {
                        EntityGroupRemoval removalInProgress = entityGroupRemovalsInProgress.get(entityGroupId);
                        if (removalInProgress != null) {
                            removalInProgress.markStale();
                        }
                        edgeCtx.getEntityGroupService().saveEntityGroup(tenantId, entityGroup.getOwnerId(), entityGroup, false);
                    } finally {
                        entityGroupAssignmentLock.unlock();
                    }
                    break;
                case ENTITY_DELETED_RPC_MESSAGE:
                    futures.add(startOrJoinRemoval(tenantId, entityGroupId));
                    break;
                case UNRECOGNIZED:
                    return handleUnsupportedMsgType(entityGroupUpdateMsg.getMsgType());
            }
        }
        if (entityGroup != null) {
            ObjectNode body = JacksonUtil.newObjectNode();
            body.put("type", entityGroup.getType().name());
            futures.add(cloudEventService.saveCloudEventAsync(tenantId, CloudEventType.ENTITY_GROUP, EdgeEventActionType.GROUP_ENTITIES_REQUEST,
                    entityGroupId, body, null));
            if (!edgeGroupAll) {
                futures.add(cloudEventService.saveCloudEventAsync(tenantId, CloudEventType.ENTITY_GROUP, EdgeEventActionType.GROUP_PERMISSIONS_REQUEST,
                        entityGroupId, body, null));
            }
        }
        return Futures.transform(Futures.allAsList(futures), voids -> null, dbCallbackExecutorService);
    }

    private ListenableFuture<Void> startOrJoinRemoval(TenantId tenantId, EntityGroupId entityGroupId) {
        SettableFuture<Void> future = SettableFuture.create();
        EntityGroupRemoval removal = entityGroupRemovalsInProgress.compute(entityGroupId, (id, removalInProgress) ->
                removalInProgress != null && !removalInProgress.isStale() ? removalInProgress : new EntityGroupRemoval(future, removalInProgress));

        if (removal.future() != future) {
            // the cloud sends a downlink again if the edge does not answer in time: join the removal that is in progress
            log.debug("[{}] Removal of entity group [{}] is already in progress", tenantId, entityGroupId);
            return removal.future();
        }
        future.addListener(() -> entityGroupRemovalsInProgress.remove(entityGroupId, removal), MoreExecutors.directExecutor());

        future.setFuture(Futures.whenAllComplete(removal.previous()).callAsync(() -> Futures.transformAsync(
                edgeCtx.getEntityGroupService().findEntityGroupByIdAsync(tenantId, entityGroupId), entityGroup -> {
                    if (entityGroup == null) {
                        log.trace("[{}] Entity group [{}] was not found", tenantId, entityGroupId);
                        return Futures.immediateVoidFuture();
                    }
                    return removeAllGroupEntitiesAndGroup(tenantId, entityGroupId, removal);
                }, dbCallbackExecutorService), MoreExecutors.directExecutor()));
        return future;
    }

    private ListenableFuture<Void> removeAllGroupEntitiesAndGroup(TenantId tenantId, EntityGroupId entityGroupId, EntityGroupRemoval removal) {
        ListenableFuture<List<EntityId>> entityIdsFuture = edgeCtx.getEntityGroupService().findAllEntityIdsAsync(tenantId, entityGroupId, new TimePageLink(Integer.MAX_VALUE));

        return Futures.transformAsync(entityIdsFuture, entityIds -> {
            List<EntityId> groupEntityIds = entityIds != null ? entityIds : Collections.emptyList();
            AtomicInteger failedCount = new AtomicInteger();
            List<ListenableFuture<Void>> removeFutures = new ArrayList<>(groupEntityIds.size());
            for (EntityId entityId : groupEntityIds) {
                ListenableFuture<Void> removeFuture = entityRemovalLimiter.submit(() -> removal.isStale() ?
                        Futures.immediateVoidFuture() : removeIfOnlyInAllGroup(tenantId, entityId, entityGroupId, removal));
                removeFutures.add(Futures.catching(removeFuture, Exception.class, e -> {
                    log.warn("[{}] Failed to remove entity [{}] of entity group [{}]: {}", tenantId, entityId, entityGroupId, e.getMessage());
                    failedCount.incrementAndGet();
                    return null;
                }, MoreExecutors.directExecutor()));
            }

            return Futures.transform(Futures.allAsList(removeFutures), v -> {
                deleteGroupUnlessStaleOrFailed(tenantId, entityGroupId, removal, failedCount.get(), groupEntityIds.size());
                return null;
            }, dbCallbackExecutorService);
        }, dbCallbackExecutorService);
    }

    private void deleteGroupUnlessStaleOrFailed(TenantId tenantId, EntityGroupId entityGroupId, EntityGroupRemoval removal, int failedCount, int entityCount) {
        // the lock makes the check and the delete atomic with respect to an assign of the group
        entityGroupAssignmentLock.lock();
        try {
            if (removal.isStale()) {
                log.info("[{}] Entity group [{}] was assigned to the edge again while it was being removed. Entity group is not removed", tenantId, entityGroupId);
                return;
            }
            if (failedCount > 0) {
                // keep the group: the next unassign of this group from the edge removes the remaining entities
                throw new RuntimeException(String.format("[%s] Failed to remove %d of %d entities of entity group [%s]. Entity group is not removed",
                        tenantId, failedCount, entityCount, entityGroupId));
            }
            edgeCtx.getEntityGroupService().deleteEntityGroup(tenantId, entityGroupId);
        } finally {
            entityGroupAssignmentLock.unlock();
        }
    }

    private ListenableFuture<Void> removeIfOnlyInAllGroup(TenantId tenantId, EntityId entityId, EntityGroupId entityGroupId, EntityGroupRemoval removal) {
        ListenableFuture<List<EntityGroupId>> entityGroupsForEntityFuture = edgeCtx.getEntityGroupService().findEntityGroupsForEntityAsync(tenantId, entityId);
        return Futures.transform(entityGroupsForEntityFuture, entityGroupIds -> {
            if (entityGroupIds != null && entityGroupIds.contains(entityGroupId) && entityGroupIds.size() == 2
                    && !removal.isStale()) {
                try {
                    cloudSynchronizationManager.getSync().set(true);
                    deleteEntityById(tenantId, entityId);
                } finally {
                    cloudSynchronizationManager.getSync().remove();
                }
            }
            return null;
        }, dbCallbackExecutorService);
    }

    private void deleteEntityById(TenantId tenantId, EntityId entityId) {
        switch (entityId.getEntityType()) {
            case DEVICE -> {
                Device deviceToDelete = edgeCtx.getDeviceService().findDeviceById(tenantId, new DeviceId(entityId.getId()));
                if (deviceToDelete != null) {
                    edgeCtx.getDeviceService().deleteDevice(tenantId, deviceToDelete.getId());
                }
            }
            case ASSET -> {
                Asset assetToDelete = edgeCtx.getAssetService().findAssetById(tenantId, new AssetId(entityId.getId()));
                if (assetToDelete != null) {
                    edgeCtx.getAssetService().deleteAsset(tenantId, assetToDelete.getId());
                }
            }
            case ENTITY_VIEW -> {
                EntityView entityViewToDelete = edgeCtx.getEntityViewService().findEntityViewById(tenantId, new EntityViewId(entityId.getId()));
                if (entityViewToDelete != null) {
                    edgeCtx.getEntityViewService().deleteEntityView(tenantId, entityViewToDelete.getId());
                }
            }
            case USER -> {
                User userToDelete = edgeCtx.getUserService().findUserById(tenantId, new UserId(entityId.getId()));
                if (userToDelete != null) {
                    edgeCtx.getUserService().deleteUser(tenantId, userToDelete.getId());
                }
            }
            case DASHBOARD -> {
                Dashboard dashboardToDelete = edgeCtx.getDashboardService().findDashboardById(tenantId, new DashboardId(entityId.getId()));
                if (dashboardToDelete != null) {
                    edgeCtx.getDashboardService().deleteDashboard(tenantId, dashboardToDelete.getId());
                }
            }
        }
    }

    public UplinkMsg processGroupEntitiesRequestMsgToCloud(CloudEvent cloudEvent) {
        EntityId entityGroupId = EntityIdFactory.getByCloudEventTypeAndUuid(cloudEvent.getType(), cloudEvent.getEntityId());
        String type = cloudEvent.getEntityBody().get("type").asText();
        EntityGroupRequestMsg entityGroupEntitiesRequestMsg = EntityGroupRequestMsg.newBuilder()
                .setEntityGroupIdMSB(entityGroupId.getId().getMostSignificantBits())
                .setEntityGroupIdLSB(entityGroupId.getId().getLeastSignificantBits())
                .setType(type)
                .build();
        UplinkMsg.Builder builder = UplinkMsg.newBuilder()
                .setUplinkMsgId(EdgeUtils.nextPositiveInt())
                .addEntityGroupEntitiesRequestMsg(entityGroupEntitiesRequestMsg);
        return builder.build();
    }

    private static final class EntityGroupRemoval {

        private final ListenableFuture<Void> future;
        private final ListenableFuture<Void> previous;
        // set when the group is assigned to the edge again: the removal skips its remaining entities and keeps the group
        private volatile boolean stale;

        EntityGroupRemoval(ListenableFuture<Void> future, EntityGroupRemoval previousRemoval) {
            this.future = future;
            this.previous = previousRemoval != null ? previousRemoval.future() : Futures.immediateVoidFuture();
        }

        ListenableFuture<Void> future() {
            return future;
        }

        ListenableFuture<Void> previous() {
            return previous;
        }

        boolean isStale() {
            return stale;
        }

        void markStale() {
            stale = true;
        }

    }

}
