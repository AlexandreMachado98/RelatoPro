package com.relatopro.app.ui.screens.fieldmode

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relatopro.app.data.local.entity.CompanyEntity
import com.relatopro.app.data.local.entity.PhotoEntity
import com.relatopro.app.data.local.entity.ReportAnswerEntity
import com.relatopro.app.data.local.entity.ReportEntity
import com.relatopro.app.data.local.entity.SignatureEntity
import com.relatopro.app.data.local.entity.TemplateEntity
import com.relatopro.app.data.local.entity.TemplateFieldEntity
import com.relatopro.app.domain.repository.CompanyRepository
import com.relatopro.app.domain.repository.ReportRepository
import com.relatopro.app.domain.repository.TemplateRepository
import com.relatopro.app.pdf.PdfGenerator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

data class AttachedFormEntry(
    val instanceId: String,
    val templateId: Long,
    val title: String
)

data class PhotoImportProgress(
    val isProcessing: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val message: String = ""
)

@HiltViewModel
class FieldModeViewModel @Inject constructor(
    private val reportRepository: ReportRepository,
    private val templateRepository: TemplateRepository,
    private val companyRepository: CompanyRepository,
    private val pdfGenerator: PdfGenerator
) : ViewModel() {

    val companies: StateFlow<List<CompanyEntity>> = companyRepository.getAllCompanies()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val availableTemplates: StateFlow<List<TemplateEntity>> = templateRepository.getAllTemplates()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _currentReport = MutableStateFlow<ReportEntity?>(null)
    val currentReport: StateFlow<ReportEntity?> = _currentReport.asStateFlow()

    private val _attachedForms = MutableStateFlow<List<AttachedFormEntry>>(emptyList())
    val attachedForms: StateFlow<List<AttachedFormEntry>> = _attachedForms.asStateFlow()

    private val _fields = MutableStateFlow<List<TemplateFieldEntity>>(emptyList())
    val fields: StateFlow<List<TemplateFieldEntity>> = _fields.asStateFlow()

    private val _answers = MutableStateFlow<Map<Long, ReportAnswerEntity>>(emptyMap())
    val answers: StateFlow<Map<Long, ReportAnswerEntity>> = _answers.asStateFlow()

    private val _photos = MutableStateFlow<List<PhotoEntity>>(emptyList())
    val photos: StateFlow<List<PhotoEntity>> = _photos.asStateFlow()

    private val _photoImportProgress = MutableStateFlow(PhotoImportProgress())
    val photoImportProgress: StateFlow<PhotoImportProgress> = _photoImportProgress.asStateFlow()

    private val _inspectorSignature = MutableStateFlow<SignatureEntity?>(null)
    val inspectorSignature: StateFlow<SignatureEntity?> = _inspectorSignature.asStateFlow()

    private val _operationSignature = MutableStateFlow<SignatureEntity?>(null)
    val operationSignature: StateFlow<SignatureEntity?> = _operationSignature.asStateFlow()

    private val _isAutoSaving = MutableStateFlow(false)
    val isAutoSaving: StateFlow<Boolean> = _isAutoSaving.asStateFlow()

    private val _lastSavedTime = MutableStateFlow<Long>(0L)
    val lastSavedTime: StateFlow<Long> = _lastSavedTime.asStateFlow()

    private var photosJob: Job? = null

    // ── Ids dos itens na tela ─────────────────────────────────────────
    // Na tela, cada item de um formulário anexado recebe um id próprio
    // ((posição do formulário + 1) * FORM_FIELD_ID_OFFSET + id real), para não colidir com o
    // mesmo item no formulário principal. No banco, sempre gravamos o id real do item e o
    // instanceId do formulário, pois report_answers/photos têm chave estrangeira para template_fields.

    /** Converte o id da tela para (id real do item, instanceId do formulário). */
    private fun toStoredFieldId(uiFieldId: Long): Pair<Long, String>? {
        if (uiFieldId < FORM_FIELD_ID_OFFSET) return uiFieldId to ""
        val formIndex = (uiFieldId / FORM_FIELD_ID_OFFSET - 1).toInt()
        val entry = _attachedForms.value.getOrNull(formIndex) ?: return null
        return (uiFieldId % FORM_FIELD_ID_OFFSET) to entry.instanceId
    }

    /** Converte o que está no banco para o id da tela; null se o formulário não está mais anexado. */
    private fun toUiFieldId(storedFieldId: Long, formInstanceId: String, attached: List<AttachedFormEntry>): Long? {
        if (formInstanceId.isBlank()) return storedFieldId
        val formIndex = attached.indexOfFirst { it.instanceId == formInstanceId }
        if (formIndex < 0) return null
        return (formIndex + 1) * FORM_FIELD_ID_OFFSET + storedFieldId
    }

    private suspend fun reloadAnswers(reportId: Long) {
        val attached = _attachedForms.value
        _answers.value = reportRepository.getReportAnswersSync(reportId)
            .mapNotNull { stored ->
                val uiId = toUiFieldId(stored.templateFieldId, stored.formInstanceId, attached) ?: return@mapNotNull null
                uiId to stored.copy(templateFieldId = uiId)
            }
            .toMap()
    }

    private fun observePhotos(reportId: Long) {
        photosJob?.cancel()
        photosJob = viewModelScope.launch {
            combine(reportRepository.getReportPhotos(reportId), _attachedForms) { stored, attached ->
                stored.mapNotNull { photo ->
                    val fieldId = photo.templateFieldId ?: return@mapNotNull photo
                    val uiId = toUiFieldId(fieldId, photo.formInstanceId, attached) ?: return@mapNotNull null
                    photo.copy(templateFieldId = uiId)
                }
            }.collect { _photos.value = it }
        }
    }

    /** Monta a foto para gravar, com o id real do item e o formulário de origem. */
    private fun newPhotoEntity(reportId: Long, uiFieldId: Long?, localPath: String, timestamp: Long): PhotoEntity? {
        val stored = if (uiFieldId == null) null else (toStoredFieldId(uiFieldId) ?: return null)
        return PhotoEntity(
            reportId = reportId,
            templateFieldId = stored?.first,
            localPath = localPath,
            timestamp = timestamp,
            description = null,
            lat = null,
            lng = null,
            formInstanceId = stored?.second ?: ""
        )
    }

    /** Grava a resposta e devolve a versão da tela, já com o id gerado pelo banco. */
    private suspend fun persistAnswer(uiAnswer: ReportAnswerEntity): ReportAnswerEntity? {
        val (fieldId, formInstanceId) = toStoredFieldId(uiAnswer.templateFieldId) ?: return null
        val newId = reportRepository.saveAnswer(
            uiAnswer.copy(templateFieldId = fieldId, formInstanceId = formInstanceId)
        )
        return uiAnswer.copy(id = newId)
    }

    /**
     * Carrega um rascunho existente para continuar a edição exatamente de onde parou,
     * restaurando formulários base e adicionais.
     */
    fun loadExistingReport(reportId: Long) {
        viewModelScope.launch {
            val report = reportRepository.getReportById(reportId) ?: return@launch
            _currentReport.value = report

            val attachedList = parseAttachedFormsJson(report.attachedFormsJson)
            _attachedForms.value = attachedList

            reloadAllFields(report, attachedList)

            // Load existing answers
            reloadAnswers(reportId)

            // Load existing signatures
            val signatures = reportRepository.getSignatures(reportId)
            _inspectorSignature.value = signatures.find {
                it.role == "RESPONSAVEL_RELATORIO" || it.role.startsWith("RESPONSAVEL")
            }
            _operationSignature.value = signatures.find {
                it.role == "PRESENTE_OPERACAO" || it.role.startsWith("PRESENTE")
            }

            // Observe photos for this report
            observePhotos(reportId)
        }
    }

    /**
     * Inicializa um novo relatório caso não esteja editando um rascunho existente.
     */
    fun initializeReportFromTemplate(templateId: Long, userCompany: String, responsible: String) {
        if (_currentReport.value != null && _currentReport.value?.templateId == templateId) {
            return // Already initialized
        }

        viewModelScope.launch {
            val template = templateRepository.getTemplateById(templateId)
            val templateFields = templateRepository.getTemplateFieldsList(templateId)
            _fields.value = templateFields
            _attachedForms.value = emptyList()

            val companyList = companyRepository.getAllCompaniesList()
            val firstCompany = companyList.firstOrNull()

            val templateName = template?.name ?: "Vistoria Técnica"
            val newReport = ReportEntity(
                templateId = templateId,
                companyId = firstCompany?.id,
                companyName = firstCompany?.name ?: "Empresa não informada",
                unit = firstCompany?.units?.split(",")?.firstOrNull()?.trim() ?: "Matriz",
                title = "$templateName - " + SimpleDateFormatUtil.currentDateFormatted(),
                reportNumber = "REP-${System.currentTimeMillis().toString().takeLast(6)}",
                date = System.currentTimeMillis(),
                responsible = responsible.ifBlank { "Alexandre Machado" },
                location = "Setor de Produção / Operação",
                lat = null,
                lng = null,
                status = "DRAFT",
                generalObservations = "",
                pdfLocalPath = null,
                syncStatus = "PENDING",
                attachedFormsJson = ""
            )

            val reportId = reportRepository.createReport(newReport)
            val created = newReport.copy(id = reportId)
            _currentReport.value = created

            // Collect photos for this report
            observePhotos(reportId)
        }
    }

    private fun parseAttachedFormsJson(jsonStr: String): List<AttachedFormEntry> {
        if (jsonStr.isBlank()) return emptyList()
        val list = mutableListOf<AttachedFormEntry>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    AttachedFormEntry(
                        instanceId = obj.optString("instanceId", "form_$i"),
                        templateId = obj.optLong("templateId"),
                        title = obj.optString("title", "Formulário Adicional")
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }

    private fun serializeAttachedFormsJson(list: List<AttachedFormEntry>): String {
        val arr = JSONArray()
        list.forEach { entry ->
            val obj = JSONObject()
            obj.put("instanceId", entry.instanceId)
            obj.put("templateId", entry.templateId)
            obj.put("title", entry.title)
            arr.put(obj)
        }
        return arr.toString()
    }

    private suspend fun reloadAllFields(report: ReportEntity, attachedList: List<AttachedFormEntry>) {
        val baseFields = templateRepository.getTemplateFieldsList(report.templateId)
        val allFields = mutableListOf<TemplateFieldEntity>()
        allFields.addAll(baseFields)

        attachedList.forEachIndexed { idx, entry ->
            val rawFields = templateRepository.getTemplateFieldsList(entry.templateId)
            val mappedFields = rawFields.map { f ->
                f.copy(
                    id = (idx + 1) * FORM_FIELD_ID_OFFSET + f.id,
                    category = "[${entry.title}] ${f.category}",
                    orderIndex = (idx + 1) * 1000 + f.orderIndex
                )
            }
            allFields.addAll(mappedFields)
        }
        _fields.value = allFields
    }

    /**
     * Adiciona um novo formulário/checklist à inspeção em andamento.
     */
    fun addTemplateToCurrentReport(templateId: Long, customTitle: String) {
        val report = _currentReport.value ?: return
        viewModelScope.launch {
            val template = templateRepository.getTemplateById(templateId) ?: return@launch
            val finalTitle = customTitle.ifBlank { template.name }
            val newEntry = AttachedFormEntry(
                instanceId = "form_${System.currentTimeMillis()}",
                templateId = templateId,
                title = finalTitle
            )
            val currentAttached = _attachedForms.value.toMutableList()
            currentAttached.add(newEntry)
            _attachedForms.value = currentAttached

            val jsonStr = serializeAttachedFormsJson(currentAttached)
            val updatedReport = report.copy(attachedFormsJson = jsonStr)
            reportRepository.updateReport(updatedReport)
            _currentReport.value = updatedReport

            reloadAllFields(updatedReport, currentAttached)
            reloadAnswers(updatedReport.id)
            triggerAutoSaveFeedback()
        }
    }

    /**
     * Remove um bloco de formulário adicional anexado à inspeção.
     */
    fun removeAttachedForm(instanceId: String) {
        val report = _currentReport.value ?: return
        viewModelScope.launch {
            val currentAttached = _attachedForms.value.toMutableList()
            val indexToRemove = currentAttached.indexOfFirst { it.instanceId == instanceId }
            if (indexToRemove < 0) return@launch

            val removed = currentAttached.removeAt(indexToRemove)
            _attachedForms.value = currentAttached

            // Apaga as respostas e fotos que pertenciam a esse formulário.
            reportRepository.deleteAnswersForForm(report.id, removed.instanceId)
            reportRepository.getPhotosForForm(report.id, removed.instanceId).forEach { photo ->
                reportRepository.deletePhoto(photo)
                runCatching { File(photo.localPath).delete() }
            }

            val jsonStr = serializeAttachedFormsJson(currentAttached)
            val updatedReport = report.copy(attachedFormsJson = jsonStr)
            reportRepository.updateReport(updatedReport)
            _currentReport.value = updatedReport

            reloadAllFields(updatedReport, currentAttached)
            reloadAnswers(updatedReport.id)
            triggerAutoSaveFeedback()
        }
    }

    private fun triggerAutoSaveFeedback() {
        _isAutoSaving.value = true
        _lastSavedTime.value = System.currentTimeMillis()
        viewModelScope.launch {
            kotlinx.coroutines.delay(600)
            _isAutoSaving.value = false
        }
    }

    fun updateReportCompanyAndLocation(
        companyId: Long?,
        companyName: String,
        unit: String,
        location: String,
        responsible: String,
        title: String
    ) {
        val report = _currentReport.value ?: return
        val updated = report.copy(
            companyId = companyId,
            companyName = companyName,
            unit = unit,
            location = location,
            responsible = responsible,
            title = title
        )
        _currentReport.value = updated
        viewModelScope.launch {
            reportRepository.updateReport(updated)
            triggerAutoSaveFeedback()
        }
    }

    fun quickCreateCompany(name: String, unit: String, onCreated: (CompanyEntity) -> Unit) {
        viewModelScope.launch {
            val newCompany = CompanyEntity(
                name = name.trim(),
                units = unit.ifBlank { "Matriz" }
            )
            val id = companyRepository.createCompany(newCompany)
            val created = newCompany.copy(id = id)
            onCreated(created)
        }
    }

    fun updateReportInfo(title: String, location: String, responsible: String) {
        val report = _currentReport.value ?: return
        val updated = report.copy(
            title = title,
            location = location,
            responsible = responsible
        )
        _currentReport.value = updated
        viewModelScope.launch {
            reportRepository.updateReport(updated)
            triggerAutoSaveFeedback()
        }
    }

    fun updateGeneralObservations(observations: String) {
        val report = _currentReport.value ?: return
        val updated = report.copy(generalObservations = observations)
        _currentReport.value = updated
        viewModelScope.launch {
            reportRepository.updateReport(updated)
            triggerAutoSaveFeedback()
        }
    }

    fun updateAnswer(fieldId: Long, answerValue: String?, observation: String?) {
        val reportId = _currentReport.value?.id ?: return

        viewModelScope.launch {
            val existingAnswer = _answers.value[fieldId]

            val newAnswer = ReportAnswerEntity(
                id = existingAnswer?.id ?: 0,
                reportId = reportId,
                templateFieldId = fieldId,
                answerValue = answerValue ?: existingAnswer?.answerValue,
                observation = observation ?: existingAnswer?.observation,
                status = "VALID"
            )

            val saved = persistAnswer(newAnswer) ?: return@launch

            val updatedMap = _answers.value.toMutableMap()
            updatedMap[fieldId] = saved
            _answers.value = updatedMap
            triggerAutoSaveFeedback()
        }
    }

    fun markAllConforme() {
        val reportId = _currentReport.value?.id ?: return
        viewModelScope.launch {
            val currentFields = _fields.value
            val updatedMap = _answers.value.toMutableMap()
            for (field in currentFields) {
                val existing = updatedMap[field.id]
                val newAnswer = ReportAnswerEntity(
                    id = existing?.id ?: 0,
                    reportId = reportId,
                    templateFieldId = field.id,
                    answerValue = "C",
                    observation = existing?.observation ?: "",
                    status = "VALID"
                )
                val saved = persistAnswer(newAnswer) ?: continue
                updatedMap[field.id] = saved
            }
            _answers.value = updatedMap
            triggerAutoSaveFeedback()
        }
    }

    fun savePhoto(templateFieldId: Long?, localPath: String) {
        val reportId = _currentReport.value?.id ?: return
        viewModelScope.launch {
            val photo = newPhotoEntity(reportId, templateFieldId, localPath, System.currentTimeMillis()) ?: return@launch
            reportRepository.savePhoto(photo)
            triggerAutoSaveFeedback()
        }
    }

    fun savePhotos(templateFieldId: Long?, localPaths: List<String>) {
        val reportId = _currentReport.value?.id ?: return
        if (localPaths.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            localPaths.forEachIndexed { index, path ->
                val photo = newPhotoEntity(reportId, templateFieldId, path, now + index) ?: return@forEachIndexed
                reportRepository.savePhoto(photo)
            }
            triggerAutoSaveFeedback()
        }
    }

    /**
     * Importa múltiplas fotos da galeria com controle estrito de concorrência (Dispatchers.IO)
     * para não travar a interface e evitar picos de consumo de memória em fotos de alta resolução.
     */
    fun importPhotosFromGallery(
        context: Context,
        uris: List<android.net.Uri>,
        templateFieldId: Long?
    ) {
        val reportId = _currentReport.value?.id ?: return
        if (uris.isEmpty()) return

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val total = uris.size
            _photoImportProgress.value = PhotoImportProgress(
                isProcessing = true,
                current = 0,
                total = total,
                message = "Preparando $total foto(s)..."
            )

            val semaphore = kotlinx.coroutines.sync.Semaphore(2) // Max 2 parallel decodes
            val now = System.currentTimeMillis()

            uris.forEachIndexed { index, uri ->
                semaphore.withPermit {
                    _photoImportProgress.value = PhotoImportProgress(
                        isProcessing = true,
                        current = index + 1,
                        total = total,
                        message = "Processando foto ${index + 1} de $total..."
                    )

                    val optimized = com.relatopro.app.utils.ImageOptimizer.optimizeUri(context, uri)
                    val photo = if (optimized != null && optimized.exists()) {
                        newPhotoEntity(reportId, templateFieldId, optimized.absolutePath, now + index)
                    } else {
                        null
                    }
                    if (photo != null) {
                        // Save incrementally so UI shows photos as they finish
                        reportRepository.savePhoto(photo)
                    }
                }
            }

            _photoImportProgress.value = PhotoImportProgress(
                isProcessing = false,
                current = total,
                total = total,
                message = "Concluído!"
            )
            triggerAutoSaveFeedback()
        }
    }

    fun deletePhoto(context: Context, photo: PhotoEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Delete record in database
            reportRepository.deletePhoto(photo)

            // Delete original file and thumbnail from disk
            try {
                val file = File(photo.localPath)
                if (file.exists()) {
                    file.delete()
                }
                com.relatopro.app.utils.ThumbnailManager.deleteThumbnail(context, photo.localPath)
            } catch (e: Exception) {
                e.printStackTrace()
            }

            triggerAutoSaveFeedback()
        }
    }

    /**
     * Troca a imagem de uma foto já lançada por outra (câmera ou galeria), mantendo o item do
     * checklist, a descrição e a posição. Usado principalmente em relatórios replicados.
     */
    fun replacePhoto(context: Context, photo: PhotoEntity, newPath: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val stored = reportRepository.getPhotoById(photo.id) ?: return@launch
            if (stored.localPath == newPath) return@launch
            reportRepository.savePhoto(stored.copy(localPath = newPath))
            try {
                val old = File(stored.localPath)
                if (old.exists()) old.delete()
                com.relatopro.app.utils.ThumbnailManager.deleteThumbnail(context, stored.localPath)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            triggerAutoSaveFeedback()
        }
    }

    /** Igual a [replacePhoto], com a nova imagem escolhida na galeria (otimizada antes de gravar). */
    fun replacePhotoFromGallery(context: Context, photo: PhotoEntity, uri: android.net.Uri) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val optimized = com.relatopro.app.utils.ImageOptimizer.optimizeUri(context, uri)
            if (optimized != null && optimized.exists()) replacePhoto(context, photo, optimized.absolutePath)
        }
    }

    fun saveSignature(
        bitmap: Bitmap,
        context: Context,
        signerName: String,
        roleTag: String,
        signerRole: String
    ) {
        val reportId = _currentReport.value?.id ?: return
        viewModelScope.launch {
            val file = File(context.filesDir, "sig_${roleTag}_${reportId}.png")
            val out = FileOutputStream(file)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.flush()
            out.close()

            val entity = SignatureEntity(
                reportId = reportId,
                name = signerName,
                role = roleTag,
                localPath = file.absolutePath,
                timestamp = System.currentTimeMillis()
            )
            reportRepository.saveSignature(entity)
            if (roleTag == "RESPONSAVEL_RELATORIO") {
                _inspectorSignature.value = entity
            } else {
                _operationSignature.value = entity
            }
            triggerAutoSaveFeedback()
        }
    }

    fun clearSignature(roleTag: String) {
        val reportId = _currentReport.value?.id ?: return
        viewModelScope.launch {
            reportRepository.deleteSignatureByRole(reportId, roleTag)
            if (roleTag == "RESPONSAVEL_RELATORIO") {
                _inspectorSignature.value = null
            } else {
                _operationSignature.value = null
            }
            triggerAutoSaveFeedback()
        }
    }

    fun finalizeReport(
        onProgress: ((current: Int, total: Int, stage: String) -> Unit)? = null,
        onPdfGenerated: (PdfGenerator.PdfGenerationResult?) -> Unit
    ) {
        val report = _currentReport.value ?: return
        viewModelScope.launch {
            val photosList = _photos.value
            val photosMap = photosList.groupBy { it.templateFieldId ?: 0L }
                .mapValues { entry -> entry.value.map { it.localPath } }

            val signaturesList = listOfNotNull(
                _inspectorSignature.value,
                _operationSignature.value
            )

            // Previous Report for Delta comparison
            val allReports = reportRepository.getAllReports().first()
            val allCompanyReports = if (report.companyId != null && report.companyId > 0) {
                allReports.filter {
                    it.companyId == report.companyId && it.id != report.id && it.status == "FINALIZED"
                }.sortedByDescending { it.date }
            } else {
                emptyList()
            }

            val previousReport = allCompanyReports.firstOrNull()
            val previousAnswers = if (previousReport != null) {
                reportRepository.getReportAnswersSync(previousReport.id)
            } else {
                emptyList()
            }

            val reportToGenerate = report.copy(status = "FINALIZED")
            val pdfResult = try {
                pdfGenerator.generateReportPdf(
                    report = reportToGenerate,
                    fields = _fields.value,
                    answers = _answers.value.values.toList(),
                    photos = photosMap,
                    signatures = signaturesList,
                    photoEntities = photosList,
                    previousReport = previousReport,
                    previousAnswers = previousAnswers,
                    onProgress = onProgress
                )
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }

            // Sem PDF, o relatório continua como rascunho para o usuário tentar de novo.
            if (pdfResult != null) {
                val finalized = reportToGenerate.copy(pdfLocalPath = pdfResult.file.absolutePath)
                reportRepository.updateReport(finalized)
                _currentReport.value = finalized
            }

            onPdfGenerated(pdfResult)
        }
    }
}

private const val FORM_FIELD_ID_OFFSET = 1_000_000L

object SimpleDateFormatUtil {
    fun currentDateFormatted(): String {
        val sdf = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.getDefault())
        return sdf.format(java.util.Date())
    }
}
