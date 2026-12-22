package com.visionassistant.application.port.delivery

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelCatalog
import com.visionassistant.domain.task.model.ModelDescriptor

interface ModelStore {
    suspend fun loadCatalog(): ModelCatalog
    suspend fun isBundleVerified(bundleId: BundleId): Boolean
    suspend fun getDescriptor(modelId: ModelRole): ModelDescriptor
}
