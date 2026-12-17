package com.relatopro.app.di

import android.content.Context
import androidx.room.Room
import com.relatopro.app.data.local.RelatoProDatabase
import com.relatopro.app.data.local.dao.CompanyDao
import com.relatopro.app.data.local.dao.ReportDao
import com.relatopro.app.data.local.dao.TemplateDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    /** Nomes dos modelos padrão criados por TemplateRepositoryImpl.seedDefaultTemplatesIfEmpty. */
    private val SEEDED_TEMPLATE_NAMES = listOf(
        "Inspeção de Extintores de Incêndio",
        "Inspeção de EPI",
        "Vistoria Predial e Instalações Elétricas",
        "Inspeção de Segurança — Caminhão Comboio",
    )

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): RelatoProDatabase {
        // Mesmo identificador de usuário usado pelos ViewModels para marcar o dono dos checklists.
        val currentUserEmail = context.getSharedPreferences("relatopro_prefs", Context.MODE_PRIVATE)
            .getString("user_email", "")?.ifBlank { "default_user" } ?: "default_user"

        val migration12 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Os checklists que já existiam foram criados pelo usuário: ficam com ele, não como globais.
                db.execSQL("ALTER TABLE templates ADD COLUMN userId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE templates ADD COLUMN isGlobal INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE templates SET userId = ? WHERE name NOT IN (?, ?, ?, ?)",
                    arrayOf<Any>(currentUserEmail, *SEEDED_TEMPLATE_NAMES.toTypedArray())
                )
                db.execSQL(
                    "UPDATE templates SET isGlobal = 1 WHERE name IN (?, ?, ?, ?)",
                    SEEDED_TEMPLATE_NAMES.toTypedArray<Any>()
                )
            }
        }

        val migration23 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reports_date ON reports(date)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reports_status ON reports(status)")
            }
        }

        val migration34 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reports ADD COLUMN companyId INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE reports ADD COLUMN companyName TEXT NOT NULL DEFAULT 'Empresa não informada'")
                db.execSQL("ALTER TABLE reports ADD COLUMN unit TEXT NOT NULL DEFAULT 'Matriz'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reports_companyId ON reports(companyId)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS companies (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        tradeName TEXT NOT NULL DEFAULT '',
                        cnpj TEXT NOT NULL DEFAULT '',
                        segment TEXT NOT NULL DEFAULT '',
                        units TEXT NOT NULL DEFAULT 'Matriz',
                        contactName TEXT NOT NULL DEFAULT '',
                        contactEmail TEXT NOT NULL DEFAULT '',
                        contactPhone TEXT NOT NULL DEFAULT '',
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_companies_name ON companies(name)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_companies_cnpj ON companies(cnpj)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS corrective_actions (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        reportId INTEGER NOT NULL,
                        companyId INTEGER,
                        templateFieldId INTEGER,
                        nonConformityTitle TEXT NOT NULL,
                        actionDescription TEXT NOT NULL,
                        responsible TEXT NOT NULL DEFAULT '',
                        deadlineDate INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL DEFAULT 'PENDING',
                        resolutionNotes TEXT NOT NULL DEFAULT '',
                        resolvedAt INTEGER,
                        createdAt INTEGER NOT NULL,
                        FOREIGN KEY(reportId) REFERENCES reports(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_corrective_actions_reportId ON corrective_actions(reportId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_corrective_actions_companyId ON corrective_actions(companyId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_corrective_actions_status ON corrective_actions(status)")
            }
        }

        val migration45 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reports ADD COLUMN attachedFormsJson TEXT NOT NULL DEFAULT ''")
            }
        }

        val migration56 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Índices que a migração 3→4 não criava (bancos vindos da v3 falhavam na validação).
                db.execSQL("CREATE INDEX IF NOT EXISTS index_corrective_actions_companyId ON corrective_actions(companyId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_corrective_actions_status ON corrective_actions(status)")

                // Respostas e fotos passam a saber de qual formulário anexado vieram.
                db.execSQL("ALTER TABLE report_answers ADD COLUMN formInstanceId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE photos ADD COLUMN formInstanceId TEXT NOT NULL DEFAULT ''")

                // Remove respostas duplicadas (mantém a mais recente) e impede novas duplicações.
                db.execSQL(
                    "DELETE FROM report_answers WHERE id NOT IN " +
                        "(SELECT MAX(id) FROM report_answers GROUP BY reportId, templateFieldId, formInstanceId)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_report_answers_reportId_templateFieldId_formInstanceId " +
                        "ON report_answers(reportId, templateFieldId, formInstanceId)"
                )

                // A migração 1→2 marcava como globais os checklists criados pelo usuário.
                db.execSQL(
                    "UPDATE templates SET isGlobal = 0, userId = ? WHERE isGlobal = 1 AND userId = '' AND name NOT IN (?, ?, ?, ?)",
                    arrayOf<Any>(currentUserEmail, *SEEDED_TEMPLATE_NAMES.toTypedArray())
                )

                // A sincronização antiga era simulada: nada foi de fato enviado.
                db.execSQL(
                    "UPDATE reports SET syncStatus = 'PENDING' WHERE syncStatus = 'SYNCED' " +
                        "AND generalObservations NOT LIKE 'Relatório importado via arquivo CSV%'"
                )
            }
        }

        return Room.databaseBuilder(
            context,
            RelatoProDatabase::class.java,
            "relatopro_db",
        )
        .addMigrations(migration12, migration23, migration34, migration45, migration56)
        .fallbackToDestructiveMigration()
        .build()
    }

    @Provides
    fun provideTemplateDao(db: RelatoProDatabase): TemplateDao = db.templateDao

    @Provides
    fun provideReportDao(db: RelatoProDatabase): ReportDao = db.reportDao

    @Provides
    fun provideCompanyDao(db: RelatoProDatabase): CompanyDao = db.companyDao

    @Provides
    @Singleton
    fun providePdfGenerator(@ApplicationContext context: Context): com.relatopro.app.pdf.PdfGenerator {
        return com.relatopro.app.pdf.PdfGenerator(context)
    }
}
