package com.relatopro.app.domain.repository

import com.relatopro.app.data.local.entity.TemplateEntity
import com.relatopro.app.data.local.entity.TemplateFieldEntity
import kotlinx.coroutines.flow.Flow

interface TemplateRepository {
    fun getAllTemplates(): Flow<List<TemplateEntity>>
    fun getTemplatesForUser(userId: String): Flow<List<TemplateEntity>>
    fun getMyChecklists(userId: String): Flow<List<TemplateEntity>>
    fun getGlobalTemplates(): Flow<List<TemplateEntity>>
    fun getTemplateFields(templateId: Long): Flow<List<TemplateFieldEntity>>
    suspend fun getTemplateFieldsList(templateId: Long): List<TemplateFieldEntity>
    suspend fun getTemplateById(id: Long): TemplateEntity?
    suspend fun createTemplate(template: TemplateEntity, fields: List<TemplateFieldEntity>): Long
    suspend fun updateTemplate(template: TemplateEntity, fields: List<TemplateFieldEntity>)
    suspend fun duplicateTemplate(templateId: Long, userId: String, newName: String? = null): Long
    /**
     * Exclui o checklist. Se ele já foi usado em relatórios, é arquivado em vez de excluído,
     * para não quebrar o histórico. Devolve true se foi excluído e false se foi arquivado.
     */
    suspend fun deleteTemplate(templateId: Long): Boolean
    suspend fun seedDefaultTemplatesIfEmpty()

    /**
     * Id do modelo interno (arquivado, sem itens) ao qual ficam ligados os relatórios
     * importados por CSV, já que eles não têm checklist de origem. Cria o modelo se faltar.
     */
    suspend fun getOrCreateImportedReportsTemplateId(): Long
}

/** Lançada ao tentar remover de um checklist itens que já têm respostas em relatórios. */
class TemplateInUseException(message: String) : Exception(message)
