// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import lombok.extern.slf4j.Slf4j;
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

    static final int ENTITY_GROUP_REMOVE_BATCH_SIZE = 10;

    private final ConcurrentMap<EntityGroupId, ListenableFuture<Void>> entityGroupRemovalsInProgress = new ConcurrentHashMap<>();

    private final Lock entityGroupCreationLock = new ReentrantLock();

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
                    entityGroupCreationLock.lock();
                    try {
                        edgeCtx.getEntityGroupService().saveEntityGroup(tenantId, entityGroup.getOwnerId(), entityGroup, false);
                    } finally {
                        entityGroupCreationLock.unlock();
                    }
                    break;
                case ENTITY_DELETED_RPC_MESSAGE:
                    ListenableFuture<EntityGroup> entityGroupByIdAsyncFuture = edgeCtx.getEntityGroupService().findEntityGroupByIdAsync(tenantId, entityGroupId);
                    ListenableFuture<Void> deleteFuture = Futures.transformAsync(entityGroupByIdAsyncFuture, entityGroupFromDb -> {
                        if (entityGroupFromDb != null) {
                            return findAllGroupEntitiesAndRemoveIfRequired(tenantId, entityGroupId);
                        } else {
                            log.trace("[{}] Entity group was not found [{}]", tenantId, entityGroupUpdateMsg);
                            return Futures.immediateFuture(null);
                        }
                    }, dbCallbackExecutorService);
                    futures.add(deleteFuture);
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

    private ListenableFuture<Void> findAllGroupEntitiesAndRemoveIfRequired(TenantId tenantId, EntityGroupId entityGroupId) {
        // the cloud sends a downlink again if the edge does not answer in time: join the removal that is in progress
        SettableFuture<Void> removalFuture = SettableFuture.create();
        ListenableFuture<Void> removalInProgress = entityGroupRemovalsInProgress.putIfAbsent(entityGroupId, removalFuture);
        if (removalInProgress != null) {
            log.debug("[{}] Removal of entity group [{}] is already in progress", tenantId, entityGroupId);
            return removalInProgress;
        }
        removalFuture.addListener(() -> entityGroupRemovalsInProgress.remove(entityGroupId, removalFuture), MoreExecutors.directExecutor());
        removalFuture.setFuture(Futures.submitAsync(() -> removeAllGroupEntitiesAndGroup(tenantId, entityGroupId), MoreExecutors.directExecutor()));
        return removalFuture;
    }

    private ListenableFuture<Void> removeAllGroupEntitiesAndGroup(TenantId tenantId, EntityGroupId entityGroupId) {
        ListenableFuture<List<EntityId>> entityIdsFuture = edgeCtx.getEntityGroupService().findAllEntityIdsAsync(tenantId, entityGroupId, new TimePageLink(Integer.MAX_VALUE));

        return Futures.transformAsync(entityIdsFuture, entityIds -> {
            List<EntityId> groupEntityIds = entityIds != null ? entityIds : Collections.emptyList();
            AtomicInteger failedCount = new AtomicInteger();
            ListenableFuture<Void> removeFuture = removeIfOnlyInAllGroupInBatches(tenantId, entityGroupId, groupEntityIds, 0, failedCount);

            return Futures.transform(removeFuture, v -> {
                if (failedCount.get() > 0) {
                    // keep the group: the next unassign of this group from the edge removes the remaining entities
                    throw new RuntimeException(String.format("[%s] Failed to remove %d of %d entities of entity group [%s]. Entity group is not removed",
                            tenantId, failedCount.get(), groupEntityIds.size(), entityGroupId));
                }
                edgeCtx.getEntityGroupService().deleteEntityGroup(tenantId, entityGroupId);
                return null;
            }, dbCallbackExecutorService);
        }, dbCallbackExecutorService);
    }

    // Removes the entities in batches: a large group must not start one DB call per entity at the same time
    private ListenableFuture<Void> removeIfOnlyInAllGroupInBatches(TenantId tenantId, EntityGroupId entityGroupId, List<EntityId> entityIds,
                                                                int fromIndex, AtomicInteger failedCount) {
        if (fromIndex >= entityIds.size()) {
            return Futures.immediateFuture(null);
        }
        int toIndex = Math.min(fromIndex + ENTITY_GROUP_REMOVE_BATCH_SIZE, entityIds.size());
        List<ListenableFuture<Void>> batchFutures = new ArrayList<>();
        for (EntityId entityId : entityIds.subList(fromIndex, toIndex)) {
            batchFutures.add(Futures.catching(removeIfOnlyInAllGroup(tenantId, entityId, entityGroupId), Exception.class, e -> {
                log.warn("[{}] Failed to remove entity [{}] of entity group [{}]: {}", tenantId, entityId, entityGroupId, e.getMessage());
                failedCount.incrementAndGet();
                return null;
            }, dbCallbackExecutorService));
        }
        return Futures.transformAsync(Futures.allAsList(batchFutures),
                v -> removeIfOnlyInAllGroupInBatches(tenantId, entityGroupId, entityIds, toIndex, failedCount), dbCallbackExecutorService);
    }

    private ListenableFuture<Void> removeIfOnlyInAllGroup(TenantId tenantId, EntityId entityId, EntityGroupId entityGroupId) {
        ListenableFuture<List<EntityGroupId>> entityGroupsForEntityFuture = edgeCtx.getEntityGroupService().findEntityGroupsForEntityAsync(tenantId, entityId);
        return Futures.transform(entityGroupsForEntityFuture, entityGroupIds -> {
            if (entityGroupIds != null && entityGroupIds.contains(entityGroupId) && entityGroupIds.size() == 2) {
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

}
