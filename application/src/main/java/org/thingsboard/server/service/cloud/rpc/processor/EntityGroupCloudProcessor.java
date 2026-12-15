// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.util.concurrent.AsyncCallable;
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
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Component
@Slf4j
public class EntityGroupCloudProcessor extends BaseEdgeProcessor {

    // The limit is shared by the removals of all entity groups: unassigning many groups at once must not exhaust the DB connection pool
    static final int ENTITY_GROUP_REMOVE_MAX_ENTITIES_IN_FLIGHT = 10;

    private final ConcurrentMap<EntityGroupId, EntityGroupRemoval> entityGroupRemovalsInProgress = new ConcurrentHashMap<>();

    // Sequence number of the latest assign (ENTITY_CREATED/UPDATED) of each entity group: a removal that started before it is stale
    private final AtomicLong entityGroupAssignSeq = new AtomicLong();
    private final ConcurrentMap<EntityGroupId, Long> entityGroupLastAssignSeq = new ConcurrentHashMap<>();

    private final Queue<Runnable> pendingEntityRemovals = new ConcurrentLinkedQueue<>();
    private final AtomicInteger entityRemovalsInFlight = new AtomicInteger();
    private final AtomicBoolean entityRemovalsStarting = new AtomicBoolean();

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
                        // a removal of this group that is in progress becomes stale: it stops and keeps the group
                        entityGroupLastAssignSeq.put(entityGroupId, entityGroupAssignSeq.incrementAndGet());
                        edgeCtx.getEntityGroupService().saveEntityGroup(tenantId, entityGroup.getOwnerId(), entityGroup, false);
                    } finally {
                        entityGroupCreationLock.unlock();
                    }
                    break;
                case ENTITY_DELETED_RPC_MESSAGE:
                    long removalSeq = entityGroupAssignSeq.get();
                    ListenableFuture<EntityGroup> entityGroupByIdAsyncFuture = edgeCtx.getEntityGroupService().findEntityGroupByIdAsync(tenantId, entityGroupId);
                    ListenableFuture<Void> deleteFuture = Futures.transformAsync(entityGroupByIdAsyncFuture, entityGroupFromDb -> {
                        if (entityGroupFromDb != null) {
                            return findAllGroupEntitiesAndRemoveIfRequired(tenantId, entityGroupId, removalSeq);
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

    private ListenableFuture<Void> findAllGroupEntitiesAndRemoveIfRequired(TenantId tenantId, EntityGroupId entityGroupId, long removalSeq) {
        EntityGroupRemoval newRemoval = new EntityGroupRemoval(removalSeq, SettableFuture.create());
        EntityGroupRemoval[] staleRemoval = new EntityGroupRemoval[1];
        EntityGroupRemoval removal = entityGroupRemovalsInProgress.compute(entityGroupId, (id, removalInProgress) -> {
            if (removalInProgress != null && !isAssignedAfter(id, removalInProgress.seq())) {
                return removalInProgress;
            }
            staleRemoval[0] = removalInProgress;
            return newRemoval;
        });
        if (removal != newRemoval) {
            // the cloud sends a downlink again if the edge does not answer in time: join the removal that is in progress
            log.debug("[{}] Removal of entity group [{}] is already in progress", tenantId, entityGroupId);
            return removal.future();
        }
        // a stale removal of this group stops without removing the group: start this removal after it
        ListenableFuture<Void> previousRemoval = staleRemoval[0] != null ? staleRemoval[0].future() : Futures.immediateVoidFuture();
        newRemoval.future().addListener(() -> entityGroupRemovalsInProgress.remove(entityGroupId, newRemoval), MoreExecutors.directExecutor());
        newRemoval.future().setFuture(Futures.whenAllComplete(previousRemoval)
                .callAsync(() -> removeAllGroupEntitiesAndGroup(tenantId, entityGroupId, removalSeq), MoreExecutors.directExecutor()));
        return newRemoval.future();
    }

    private ListenableFuture<Void> removeAllGroupEntitiesAndGroup(TenantId tenantId, EntityGroupId entityGroupId, long removalSeq) {
        ListenableFuture<List<EntityId>> entityIdsFuture = edgeCtx.getEntityGroupService().findAllEntityIdsAsync(tenantId, entityGroupId, new TimePageLink(Integer.MAX_VALUE));

        return Futures.transformAsync(entityIdsFuture, entityIds -> {
            List<EntityId> groupEntityIds = entityIds != null ? entityIds : Collections.emptyList();
            AtomicInteger failedCount = new AtomicInteger();
            List<ListenableFuture<Void>> removeFutures = new ArrayList<>(groupEntityIds.size());
            for (EntityId entityId : groupEntityIds) {
                ListenableFuture<Void> removeFuture = submitEntityRemoval(() -> isAssignedAfter(entityGroupId, removalSeq) ?
                        Futures.immediateVoidFuture() : removeIfOnlyInAllGroup(tenantId, entityId, entityGroupId, removalSeq));
                removeFutures.add(Futures.catching(removeFuture, Exception.class, e -> {
                    log.warn("[{}] Failed to remove entity [{}] of entity group [{}]: {}", tenantId, entityId, entityGroupId, e.getMessage());
                    failedCount.incrementAndGet();
                    return null;
                }, MoreExecutors.directExecutor()));
            }

            return Futures.transform(Futures.allAsList(removeFutures), v -> {
                // the lock makes the check and the delete atomic with respect to an assign of the group
                entityGroupCreationLock.lock();
                try {
                    if (isAssignedAfter(entityGroupId, removalSeq)) {
                        log.info("[{}] Entity group [{}] was assigned to the edge again while it was being removed. Entity group is not removed", tenantId, entityGroupId);
                        return null;
                    }
                    if (failedCount.get() > 0) {
                        // keep the group: the next unassign of this group from the edge removes the remaining entities
                        throw new RuntimeException(String.format("[%s] Failed to remove %d of %d entities of entity group [%s]. Entity group is not removed",
                                tenantId, failedCount.get(), groupEntityIds.size(), entityGroupId));
                    }
                    edgeCtx.getEntityGroupService().deleteEntityGroup(tenantId, entityGroupId);
                    entityGroupLastAssignSeq.remove(entityGroupId);
                } finally {
                    entityGroupCreationLock.unlock();
                }
                return null;
            }, dbCallbackExecutorService);
        }, dbCallbackExecutorService);
    }

    private boolean isAssignedAfter(EntityGroupId entityGroupId, long removalSeq) {
        Long lastAssignSeq = entityGroupLastAssignSeq.get(entityGroupId);
        return lastAssignSeq != null && lastAssignSeq > removalSeq;
    }

    private ListenableFuture<Void> removeIfOnlyInAllGroup(TenantId tenantId, EntityId entityId, EntityGroupId entityGroupId, long removalSeq) {
        ListenableFuture<List<EntityGroupId>> entityGroupsForEntityFuture = edgeCtx.getEntityGroupService().findEntityGroupsForEntityAsync(tenantId, entityId);
        return Futures.transform(entityGroupsForEntityFuture, entityGroupIds -> {
            if (entityGroupIds != null && entityGroupIds.contains(entityGroupId) && entityGroupIds.size() == 2
                    && !isAssignedAfter(entityGroupId, removalSeq)) {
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

    // Queues the removal of an entity and starts it when fewer than ENTITY_GROUP_REMOVE_MAX_ENTITIES_IN_FLIGHT removals are in flight
    private ListenableFuture<Void> submitEntityRemoval(AsyncCallable<Void> entityRemoval) {
        SettableFuture<Void> result = SettableFuture.create();
        pendingEntityRemovals.add(() -> {
            ListenableFuture<Void> future = Futures.submitAsync(entityRemoval, MoreExecutors.directExecutor());
            future.addListener(() -> {
                entityRemovalsInFlight.decrementAndGet();
                startPendingEntityRemovals();
            }, MoreExecutors.directExecutor());
            result.setFuture(future);
        });
        startPendingEntityRemovals();
        return result;
    }

    private void startPendingEntityRemovals() {
        // one thread at a time starts the pending removals, so a removal that completes at once does not start the next one recursively
        while (entityRemovalsStarting.compareAndSet(false, true)) {
            try {
                while (entityRemovalsInFlight.get() < ENTITY_GROUP_REMOVE_MAX_ENTITIES_IN_FLIGHT) {
                    Runnable entityRemoval = pendingEntityRemovals.poll();
                    if (entityRemoval == null) {
                        break;
                    }
                    entityRemovalsInFlight.incrementAndGet();
                    entityRemoval.run();
                }
            } finally {
                entityRemovalsStarting.set(false);
            }
            // a removal may have completed or been queued by another thread before the flag was cleared
            if (pendingEntityRemovals.isEmpty() || entityRemovalsInFlight.get() >= ENTITY_GROUP_REMOVE_MAX_ENTITIES_IN_FLIGHT) {
                return;
            }
        }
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

    private record EntityGroupRemoval(long seq, SettableFuture<Void> future) {
    }

}
