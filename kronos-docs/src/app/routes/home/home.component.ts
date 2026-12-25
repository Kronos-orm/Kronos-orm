import {Component, ElementRef, inject} from '@angular/core';
import {RouterLink} from '@angular/router';
import {AppService} from '../../app.service';
import {SiteHeaderComponent} from './components/site-header.component';
import {ColumnMappingComponent} from './components/column-mapping.component';
import {RevealIllustrationDirective} from './components/reveal-illustration.directive';
import {HomeCodeComponent} from './components/home-code.component';
import {ReplayStrokesDirective} from './components/replay-strokes.directive';
import {KronosPortraitComponent} from './components/kronos-portrait.component';
import {BenchmarkOverviewComponent} from './components/benchmark-overview.component';
import {QueryExampleComponent} from './components/query-example.component';
import {GRADLE_GROOVY_INSTALL_CODE, GRADLE_INSTALL_CODE, MAVEN_INSTALL_CODE, TOOLCHAIN_INSTALL_CODE} from './home-install-examples';

type LocalizedText = {zh: string; en: string};
type Summary = {title: LocalizedText; copy: LocalizedText};
type Capability = Summary & {label: string; docPath: string};
type Entry = Summary & {href: string};

@Component({
    selector: 'app-home',
    imports: [RouterLink, SiteHeaderComponent, HomeCodeComponent, ColumnMappingComponent, RevealIllustrationDirective, QueryExampleComponent, KronosPortraitComponent, ReplayStrokesDirective, BenchmarkOverviewComponent],
    templateUrl: './home.component.html',
    styleUrl: './home.component.css'
})
export class HomeComponent {
    // Page one omits skip entirely so SQL Server can use TOP.
    offset = 0;

    readonly shortcuts = [
        {zh: '实体映射', en: 'Mapping', path: 'mapping/kpojo'},
        {zh: '查询', en: 'Select', path: 'query/select'},
        {zh: '关联查询', en: 'Join', path: 'query/join'},
        {zh: '插入', en: 'Insert', path: 'mutation/insert'},
        {zh: '更新', en: 'Update', path: 'mutation/update'},
        {zh: '删除', en: 'Delete', path: 'mutation/delete'},
        {zh: '事务', en: 'Transactions', path: 'database/transactions'},
        {zh: '级联', en: 'Cascades', path: 'advanced/cascade'},
        {zh: '多平台', en: 'KMP', path: 'getting-started/kmp'}
    ];

    private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
    activeGuide = 0;
    activeApi = 0;

    /** Return focus to the first navigation link as well as moving the viewport. */
    backToTop(): void {
        const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        this.host.querySelector<HTMLElement>('kronos-site-header a')?.focus({preventScroll: true});
        this.host.scrollIntoView({block: 'start', behavior: reducedMotion ? 'instant' : 'smooth'});
    }

    readonly installTools = [
        {
            title: 'Kotlin Toolchain', file: 'module.yaml', code: TOOLCHAIN_INSTALL_CODE,
            provider: ['com.kotlinorm.generated.factory.AppGeneratedTypeProvider']
        },
        {title: 'Gradle (Kotlin DSL)', file: 'build.gradle.kts', code: GRADLE_INSTALL_CODE},
        {title: 'Gradle (Groovy DSL)', file: 'build.gradle', code: GRADLE_GROOVY_INSTALL_CODE},
        {title: 'Maven', file: 'pom.xml', code: MAVEN_INSTALL_CODE}
    ];
    activeInstall = this.installTools[0];

    selectBuildTool(file: string): void {
        const selected = this.installTools.find(tool => tool.file === file);
        if (selected) this.activeInstall = selected;
    }

    readonly capabilities: Capability[] = [
        {
            label: '01',
            title: {zh: '零运行时反射', en: 'Zero runtime reflection'},
            copy: {
                zh: '编译器生成映射代码，省去运行时的字段扫描和反射调用。',
                en: 'The compiler generates mapping code so the ORM can read and write fields without runtime reflection.'
            },
            docPath: 'resources/benchmark'
        },
        {
            label: '02',
            title: {zh: 'Kotlin 原生 DSL', en: 'Kotlin-native DSL'},
            copy: {
                zh: '直接使用 ==、>、<、in、like 编写条件，无需堆叠 eq、gt、lt 等样板调用。',
                en: 'Write conditions with ==, >, <, in and like directly, without stacking eq, gt and lt boilerplate.'
            },
            docPath: 'query/conditions'
        },
        {
            label: '03',
            title: {zh: '多数据库支持', en: 'Multi-database support'},
            copy: {
                zh: '七种内置方言负责标识符引用、分页、类型和表结构操作。',
                en: 'Seven dialects cover identifier quoting, pagination, types and schema operations.'
            },
            docPath: 'database/dialect-support'
        },
        {
            label: '04',
            title: {zh: '关联与事务', en: 'Relations and transactions'},
            copy: {
                zh: '事务、级联、一对一、一对多、多对多、表结构同步、序列化、跨库查询覆盖常见 ORM 场景。',
                en: 'Transactions, cascades, one-to-one, one-to-many, many-to-many, schema sync, serialization and cross-database queries.'
            },
            docPath: 'advanced/cascade'
        },
        {
            label: '05',
            title: {zh: '内置策略', en: 'Built-in strategies'},
            copy: {
                zh: '逻辑删除、乐观锁、创建时间、更新时间、命名策略和空值策略均可按项目配置。',
                en: 'Logical deletion, optimistic lock, create/update timestamps, naming strategy and no-value strategy are configurable.'
            },
            docPath: 'configuration/common-strategy'
        },
        {
            label: '06',
            title: {zh: '框架与平台接入', en: 'Framework and platform integration'},
            copy: {
                zh: 'Spring Boot、Ktor、Vert.x、Solon、Android 与 iOS SQLite 共享同一套 ORM DSL。',
                en: 'Spring Boot, Ktor, Vert.x, Solon, Android, and iOS SQLite applications share the same ORM DSL.'
            },
            docPath: 'database/android-sqlite'
        }
    ];

    readonly docsEntries: Capability[] = [
        {
            label: '01',
            title: {zh: '快速上手', en: 'Quick start'},
            copy: {zh: '安装依赖、配置插件、连接数据库，跑通第一组 CRUD。', en: 'Install dependencies, configure the plugin, connect a database and run the first CRUD flow.'},
            docPath: 'getting-started/quick-start'
        },
        {
            label: '02',
            title: {zh: '数据库操作', en: 'Database operations'},
            copy: {zh: '表操作、命名参数 SQL、增删改查、Upsert、Join 和事务。', en: 'Table operations, named SQL parameters, CRUD, upserts, joins and transactions.'},
            docPath: 'mutation/insert'
        },
        {
            label: '03',
            title: {zh: 'Android SQLite', en: 'Android SQLite'},
            copy: {zh: 'Android/JVM、SQLiteDatabase wrapper 与 KPojo CRUD。', en: 'Android/JVM, SQLiteDatabase wrappers, and KPojo CRUD.'},
            docPath: 'database/android-sqlite'
        },
        {
            label: '04',
            title: {zh: 'iOS SQLite', en: 'iOS SQLite'},
            copy: {zh: 'SwiftUI 应用、共享 KPojo 模型、SQLite 连接与事务。', en: 'A SwiftUI app with shared KPojo models, SQLite connections, and transactions.'},
            docPath: 'database/native-sqlite'
        },
        {
            label: '05',
            title: {zh: '插件与集成', en: 'Plugins and integration'},
            copy: {zh: '数据源包装器、数据库支持、日志、语言扩展、LastInsertId、数据守卫和代码生成器。', en: 'Data-source wrapper, database support, logging, language extension, LastInsertId, data guard and code generator.'},
            docPath: 'database/custom-wrapper'
        },
        {
            label: '06',
            title: {zh: 'AI 协作指南', en: 'AI collaboration guide'},
            copy: {zh: '为代码助手提供 Kronos API 和贡献流程上下文，生成更贴近项目习惯的代码。', en: 'Give coding assistants Kronos API and contribution context so generated code follows project conventions.'},
            docPath: 'resources/using-kronos-with-ai'
        },
        {
            label: '07',
            title: {zh: 'IntelliJ IDEA / KEFS', en: 'IntelliJ IDEA / KEFS'},
            copy: {zh: '在 IntelliJ IDEA 中启用投影补全、类型提示和 DSL 诊断。', en: 'Enable projection completion, type hints and DSL diagnostics in IntelliJ IDEA.'},
            docPath: 'resources/kefs'
        },
        {
            label: '08',
            title: {zh: 'OpenIDEA 插件', en: 'OpenIDEA plugin'},
            copy: {zh: '查看安装步骤和插件下载，试用投影字段补全和类型提示。', en: 'Find setup instructions and releases, and try typed projection completion.'},
            docPath: 'resources/openidea'
        }
    ];

    readonly blogEntries: Entry[] = [
        {
            title: {zh: 'Kotlin 多平台支持', en: 'Kotlin multiplatform support'},
            copy: {
                zh: 'Kronos 当前对 Kotlin 多平台的支持情况，以及后续开发和发布计划。',
                en: 'Current Kotlin multiplatform support in Kronos, plus development and release plans.'
            },
            href: 'kotlin-multiplatform-support'
        },
        {
            title: {zh: 'Kronos 代码生成器', en: 'Code generation framework'},
            copy: {
                zh: '根据数据库表结构生成 Kotlin ORM 类和常用 Kotlin Class 的配置方式。',
                en: 'Generate Kotlin ORM classes and common Kotlin classes from database table structures.'
            },
            href: 'code-generation-support'
        },
        {
            title: {zh: '用 KEFS 在编辑器中分析 Kronos', en: 'Kronos editor support with KEFS'},
            copy: {
                zh: '通过 KEFS 加载 Kronos 编译器支持，为生成投影提供补全、类型和 DSL 诊断。',
                en: 'Load Kronos compiler support through KEFS for projection completion, inferred types and DSL diagnostics.'
            },
            href: 'kefs-editor-support'
        }
    ];

    readonly apiEntries: Entry[] = [
        {
            title: {zh: 'Core', en: 'Core'},
            copy: {zh: '核心 DSL、语句构建、KPojo 能力和通用类型参考。', en: 'Core DSL, statement builders, KPojo capabilities and common type references.'},
            href: '/api/kronos-core/index.html'
        },
        {
            title: {zh: 'JDBC Wrapper', en: 'JDBC Wrapper'},
            copy: {zh: '数据源包装、执行器、事务和 JDBC 集成 API。', en: 'Data-source wrapper, executor, transaction and JDBC integration APIs.'},
            href: '/api/kronos-jdbc-wrapper/index.html'
        },
        {
            title: {zh: 'Compiler Plugin', en: 'Compiler Plugin'},
            copy: {zh: '插件模块的扩展点、生成逻辑和内部 API 参考。', en: 'Extension points, generation logic and internal APIs for the plugin module.'},
            href: '/api/kronos-compiler-plugin/index.html'
        },
        {
            title: {zh: 'Codegen', en: 'Codegen'},
            copy: {zh: '数据库结构读取、代码生成配置和模板相关 API。', en: 'Database schema reading, code-generation configuration and template APIs.'},
            href: '/api/kronos-codegen/index.html'
        },
        {
            title: {zh: 'Logging', en: 'Logging'},
            copy: {zh: '日志适配器、日志任务和运行时日志配置 API。', en: 'Logging adapters, logging tasks and runtime logging configuration APIs.'},
            href: '/api/kronos-logging/index.html'
        },
        {
            title: {zh: 'Syntax', en: 'Syntax'},
            copy: {zh: 'SQL 语法校验和语句遍历相关 API。', en: 'SQL syntax validation and statement traversal APIs.'},
            href: '/api/kronos-syntax/index.html'
        },
        {
            title: {zh: 'Maven Plugin', en: 'Maven Plugin'},
            copy: {zh: 'Maven 编译器插件接入和配置 API。', en: 'Maven compiler-plugin integration and configuration APIs.'},
            href: '/api/kronos-maven-plugin/index.html'
        },
        {
            title: {zh: 'Gradle Plugin', en: 'Gradle Plugin'},
            copy: {zh: 'Gradle 插件注册、配置和编译器插件接入 API。', en: 'Gradle plugin registration, configuration and compiler-plugin integration APIs.'},
            href: '/api/kronos-gradle-plugin/index.html'
        }
    ];

    constructor(private readonly appService: AppService) {}

    get isZh(): boolean {
        return this.appService.language === 'zh-CN';
    }

    text(value: LocalizedText): string {
        return this.isZh ? value.zh : value.en;
    }

    docRoute(path: string): string {
        return `/documentation/${this.appService.language}/${path}`;
    }
}
