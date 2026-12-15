// Angular 21 targets ES2022; the home page also runs only in the browser.
/* eslint-env browser, es2022 */
/* eslint-disable @lwc/lwc/no-restricted-browser-globals-during-ssr, es-x/no-classes, es-x/no-class-fields, es-x/no-arrow-functions, es-x/no-optional-chaining, es-x/no-for-of-loops */
import {CommonModule} from '@angular/common';
import {AfterViewInit, Component, ElementRef, OnDestroy, signal, viewChild, viewChildren} from '@angular/core';
import {RouterLink} from '@angular/router';
import {AppService} from '../../app.service';
import {LanguageSwitchComponent} from '../../components/language-switch/language-switch.component';
import {HomeUniverseComponent} from './home-universe.component';

type LocalizedText = {
    zh: string;
    en: string;
};

type CodeToken = {
    text: string;
    kind: string;
};

type Capability = {
    label: string;
    title: LocalizedText;
    copy: LocalizedText;
    docPath?: string;
};

type Entry = {
    label: string;
    title: LocalizedText;
    copy: LocalizedText;
    action: LocalizedText;
    docPath?: string;
    route?: string;
    href?: string;
};

const KEYWORDS = new Set([
    'data',
    'class',
    'val',
    'var',
    'fun',
    'true',
    'false',
    'null',
    'object',
    'interface',
    'return',
    'by',
    'in',
    'as'
]);

@Component({
  selector: 'app-home',
  standalone: true,
  imports: [CommonModule, RouterLink, LanguageSwitchComponent, HomeUniverseComponent],
  templateUrl: './home.component.html',
  styleUrl: './home.component.css'
})
export class HomeComponent implements AfterViewInit, OnDestroy {
    public activeInstall = 0;
    public readonly storyProgress = signal(0);
    private readonly heroSection = viewChild<ElementRef<HTMLElement>>('heroSection');
    private readonly storySection = viewChild<ElementRef<HTMLElement>>('storySection');
    private readonly scrollSections = viewChildren<ElementRef<HTMLElement>>('scrollSection');
    private scrollFrame = 0;
    private readonly motion = typeof window === 'undefined' || !window.matchMedia('(prefers-reduced-motion: reduce)').matches;

    private readonly scheduleScrollUpdate = (): void => {
        if (!this.scrollFrame) this.scrollFrame = requestAnimationFrame(this.updateScroll);
    };

    private readonly updateScroll = (): void => {
        this.scrollFrame = 0;
        if (!this.motion) return;
        const hero = this.heroSection()?.nativeElement;
        if (hero) {
            const rect = hero.getBoundingClientRect();
            const progress = Math.max(0, Math.min(1, -rect.top / (rect.height * 0.72)));
            hero.style.setProperty('--hero-shift', `${progress * -110}px`);
            hero.style.setProperty('--hero-turn', `${progress * -35}deg`);
            hero.style.setProperty('--hero-scale', `${1 - progress * 0.28}`);
            hero.style.setProperty('--hero-opacity', `${1 - progress * 0.82}`);
            hero.style.setProperty('--hero-copy-shift', `${progress * -85}px`);
            hero.style.setProperty('--hero-copy-opacity', `${1 - progress * 0.72}`);
        }
        const story = this.storySection()?.nativeElement;
        if (story) {
            const rect = story.getBoundingClientRect();
            const distance = Math.max(1, rect.height - window.innerHeight);
            const progress = Math.max(0, Math.min(1, -rect.top / distance));
            this.storyProgress.set(progress);
            story.style.setProperty('--story-progress', `${progress * 100}%`);
            const exit = Math.max(0, Math.min(1, (progress - 0.91) / 0.09));
            story.style.setProperty('--story-opacity', `${1 - exit}`);
            story.style.setProperty('--story-scale', `${1 - exit * 0.22}`);
            story.style.setProperty('--story-turn', `${exit * 18}deg`);
            story.style.setProperty('--story-shift', `${exit * -90}px`);
        }
        for (const sectionRef of this.scrollSections()) {
            const section = sectionRef.nativeElement;
            const rect = section.getBoundingClientRect();
            const entry = Math.max(0, Math.min(1, (window.innerHeight - rect.top) / (window.innerHeight * 0.85)));
            const drift = Math.max(0, Math.min(1, (window.innerHeight - rect.top) / (rect.height + window.innerHeight)));
            section.style.setProperty('--enter-y', `${(1 - entry) * 140}px`);
            section.style.setProperty('--enter-y-half', `${(1 - entry) * 85}px`);
            section.style.setProperty('--enter-turn', `${(1 - entry) * 25}deg`);
            section.style.setProperty('--enter-turn-neg', `${(1 - entry) * -25}deg`);
            section.style.setProperty('--enter-left', `${(1 - entry) * -110}px`);
            section.style.setProperty('--enter-right', `${(1 - entry) * 110}px`);
            section.style.setProperty('--enter-opacity', `${0.06 + entry * 0.94}`);
            section.style.setProperty('--section-drift', `${drift * 100}%`);
        }
    };

    public ngAfterViewInit(): void {
        if (typeof window === 'undefined') return;
        window.addEventListener('scroll', this.scheduleScrollUpdate, {passive: true});
        window.addEventListener('resize', this.scheduleScrollUpdate);
        this.scheduleScrollUpdate();
    }

    ngOnDestroy(): void {
        if (typeof window === 'undefined') return;
        window.removeEventListener('scroll', this.scheduleScrollUpdate);
        window.removeEventListener('resize', this.scheduleScrollUpdate);
        cancelAnimationFrame(this.scrollFrame);
    }

    moveCapability(event: PointerEvent): void {
        const card = event.currentTarget as HTMLElement;
        const bounds = card.getBoundingClientRect();
        const x = (event.clientX - bounds.left) / bounds.width - 0.5;
        const y = (event.clientY - bounds.top) / bounds.height - 0.5;
        card.style.setProperty('--card-rx', `${-y * 5}deg`);
        card.style.setProperty('--card-ry', `${x * 5}deg`);
        card.style.setProperty('--card-x', `${(x + 0.5) * 100}%`);
        card.style.setProperty('--card-y', `${(y + 0.5) * 100}%`);
    }

    resetCapability(event: PointerEvent): void {
        const card = event.currentTarget as HTMLElement;
        card.style.setProperty('--card-rx', '0deg');
        card.style.setProperty('--card-ry', '0deg');
    }

    readonly dbLogos = ['MySQL', 'PostgreSQL', 'SQLite', 'H2', 'SQL Server', 'Oracle', 'DM8'];

    public readonly installTools = ['Kotlin Toolchain', 'Gradle (Kotlin DSL)', 'Gradle (Groovy DSL)', 'Maven'];

    public readonly toolchainInstallCode = [
        'product: jvm/app',
        '',
        'dependencies:',
        '  - com.kotlinorm:kronos-core:0.4.0',
        '',
        'settings:',
        '  kotlin:',
        '    version: 2.4.21',
        '    compileIncrementally: false',
        '    freeCompilerArgs:',
        '      - -Xcollection-literals',
        '      - -Xcontext-sensitive-resolution',
        '    compilerPlugins:',
        '      - id: kronos-compiler-plugin',
        '        dependency: com.kotlinorm:kronos-compiler-plugin:0.4.0',
        '        options:',
        '          generated-provider-id: com.example:app:main',
        '          generated-provider-fq-name: com.kotlinorm.generated.factory.AppGeneratedTypeProvider'
    ];

    public readonly gradleInstallCode = [
        'plugins {',
        '    kotlin("jvm") version "2.4.21"',
        '    id("com.kotlinorm.kronos-gradle-plugin") version "0.4.0"',
        '}',
        '',
        'kotlin {',
        '    compilerOptions {',
        '        freeCompilerArgs.addAll("-Xcollection-literals", "-Xcontext-sensitive-resolution")',
        '    }',
        '}',
        '',
        'dependencies {',
        '    implementation("com.kotlinorm:kronos-core:0.4.0")',
        '}'
    ];

    public readonly gradleGroovyInstallCode = [
        'plugins {',
        "    id 'org.jetbrains.kotlin.jvm' version '2.4.21'",
        "    id 'com.kotlinorm.kronos-gradle-plugin' version '0.4.0'",
        '}',
        '',
        'kotlin {',
        '    compilerOptions {',
        '        freeCompilerArgs.addAll("-Xcollection-literals", "-Xcontext-sensitive-resolution")',
        '    }',
        '}',
        '',
        'dependencies {',
        "    implementation 'com.kotlinorm:kronos-core:0.4.0'",
        '}'
    ];

    public readonly mavenInstallCode = [
        '<project>',
        '    <properties>',
        '        <kotlin.version>2.4.21</kotlin.version>',
        '        <kronos.version>0.4.0</kronos.version>',
        '    </properties>',
        '',
        '    <dependencies>',
        '        <dependency>',
        '            <groupId>com.kotlinorm</groupId>',
        '            <artifactId>kronos-core</artifactId>',
        '            <version>${kronos.version}</version>',
        '        </dependency>',
        '    </dependencies>',
        '',
        '    <build>',
        '        <plugins>',
        '            <plugin>',
        '                <groupId>org.jetbrains.kotlin</groupId>',
        '                <artifactId>kotlin-maven-plugin</artifactId>',
        '                <version>${kotlin.version}</version>',
        '                <extensions>true</extensions>',
        '                <configuration>',
        '                    <args>',
        '                        <arg>-Xcollection-literals</arg>',
        '                        <arg>-Xcontext-sensitive-resolution</arg>',
        '                    </args>',
        '                    <compilerPlugins>',
        '                        <plugin>kronos-maven-plugin</plugin>',
        '                    </compilerPlugins>',
        '                </configuration>',
        '                <dependencies>',
        '                    <dependency>',
        '                        <groupId>com.kotlinorm</groupId>',
        '                        <artifactId>kronos-maven-plugin</artifactId>',
        '                        <version>${kronos.version}</version>',
        '                    </dependency>',
        '                </dependencies>',
        '            </plugin>',
        '        </plugins>',
        '    </build>',
        '</project>'
    ];

    public get installCode(): string[] {
        switch (this.activeInstall) {
            case 1: return this.gradleInstallCode;
            case 2: return this.gradleGroovyInstallCode;
            case 3: return this.mavenInstallCode;
            default: return this.toolchainInstallCode;
        }
    }

    public get installFileName(): string {
        switch (this.activeInstall) {
            case 1: return 'build.gradle.kts';
            case 2: return 'build.gradle';
            case 3: return 'pom.xml';
            default: return 'module.yaml';
        }
    }

    public get installationUrl(): string {
        return this.docRoute('getting-started/installation');
    }

    readonly capabilities: Capability[] = [
        {
            label: '01',
            title: {zh: '零运行时反射', en: 'Zero runtime reflection'},
            copy: {
                zh: '构建期生成映射代码，运行时避免 ORM 映射依赖反射调用，减少反射相关的启动和分配开销。',
                en: 'Mapping code is generated during build, so ORM mapping does not depend on runtime reflection and avoids reflection-related startup and allocation overhead.'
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
                zh: '内置 MySQL、PostgreSQL、SQLite、H2、SQL Server、Oracle、DM8（达梦）方言。',
                en: 'Built-in dialects for MySQL, PostgreSQL, SQLite, H2, SQL Server, Oracle, and DM8 (Dameng).'
            },
            docPath: 'database/dialect-support'
        },
        {
            label: '04',
            title: {zh: '功能完备', en: 'Full-featured'},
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

    readonly docsEntries: Entry[] = [
        {
            label: 'Docs',
            title: {zh: '快速上手', en: 'Quick start'},
            copy: {zh: '安装依赖、配置插件、连接数据库，跑通第一组 CRUD。', en: 'Install dependencies, configure the plugin, connect a database and run the first CRUD flow.'},
            action: {zh: '打开指南', en: 'Open guide'},
            docPath: 'getting-started/quick-start'
        },
        {
            label: 'CRUD',
            title: {zh: '数据库操作', en: 'Database operation'},
            copy: {zh: '表操作、命名参数 SQL、insert、delete、update、upsert、select、join 和事务。', en: 'Table operations, named-argument SQL, insert, delete, update, upsert, select, join and transactions.'},
            action: {zh: '查看章节', en: 'View chapter'},
            docPath: 'mutation/insert'
        },
        {
            label: 'Android',
            title: {zh: 'Android SQLite', en: 'Android SQLite'},
            copy: {zh: 'Android/JVM、SQLiteDatabase wrapper 与 KPojo CRUD。', en: 'Android/JVM, SQLiteDatabase wrappers, and KPojo CRUD.'},
            action: {zh: '打开指南', en: 'Open guide'},
            docPath: 'database/android-sqlite'
        },
        {
            label: 'iOS',
            title: {zh: 'iOS SQLite', en: 'iOS SQLite'},
            copy: {zh: 'SwiftUI 应用、共享 KPojo 模型、SQLite 连接与事务。', en: 'A SwiftUI app with shared KPojo models, SQLite connections, and transactions.'},
            action: {zh: '打开指南', en: 'Open guide'},
            docPath: 'database/native-sqlite'
        },
        {
            label: 'Plugin',
            title: {zh: '插件与集成', en: 'Plugins and integration'},
            copy: {zh: '数据源包装器、数据库支持、日志、语言扩展、LastInsertId、数据守卫和代码生成器。', en: 'Data-source wrapper, database support, logging, language extension, LastInsertId, data guard and code generator.'},
            action: {zh: '查看插件', en: 'View plugins'},
            docPath: 'database/custom-wrapper'
        },
        {
            label: 'AI',
            title: {zh: 'AI 协作指南', en: 'AI collaboration guide'},
            copy: {zh: '为代码助手提供 Kronos API 和贡献流程上下文，生成更贴近项目习惯的代码。', en: 'Give coding assistants Kronos API and contribution context so generated code follows project conventions.'},
            action: {zh: '查看指南', en: 'View guide'},
            docPath: 'resources/using-kronos-with-ai'
        }
    ];

    readonly blogEntries: Entry[] = [
        {
            label: 'Blog',
            title: {zh: 'Kotlin 多平台支持', en: 'Kotlin multiplatform support'},
            copy: {
                zh: 'Kronos 当前对 Kotlin 多平台的支持情况，以及后续开发和发布计划。',
                en: 'Current Kotlin multiplatform support in Kronos, plus development and release plans.'
            },
            action: {zh: '阅读文章', en: 'Read article'},
            route: '/blog',
            href: 'kotlin-multiplatform-support'
        },
        {
            label: 'Blog',
            title: {zh: 'Kronos 代码生成器', en: 'Code generation framework'},
            copy: {
                zh: '根据数据库表结构生成 Kotlin ORM 类和常用 Kotlin Class 的配置方式。',
                en: 'Generate Kotlin ORM classes and common Kotlin classes from database table structures.'
            },
            action: {zh: '阅读文章', en: 'Read article'},
            route: '/blog',
            href: 'code-generation-support'
        },
        {
            label: 'Blog',
            title: {zh: '使用 KEFS 支持 Kronos 编辑器分析', en: 'Kronos editor support with KEFS'},
            copy: {
                zh: '通过 KEFS 加载 Kronos 编译器支持，为生成投影提供补全、类型和 DSL 诊断。',
                en: 'Load Kronos compiler support through KEFS for projection completion, inferred types and DSL diagnostics.'
            },
            action: {zh: '阅读文章', en: 'Read article'},
            route: '/blog',
            href: 'kefs-editor-support'
        }
    ];

    readonly apiEntries: Entry[] = [
        {
            label: 'API',
            title: {zh: 'Kronos Core API 文档', en: 'Kronos Core API Docs'},
            copy: {zh: '核心 DSL、语句构建、KPojo 能力和通用类型参考。', en: 'Core DSL, statement builders, KPojo capabilities and common type references.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-core/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos JDBC Wrapper API 文档', en: 'Kronos JDBC Wrapper API Docs'},
            copy: {zh: '数据源包装、执行器、事务和 JDBC 集成 API。', en: 'Data-source wrapper, executor, transaction and JDBC integration APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-jdbc-wrapper/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Compiler Plugin API 文档', en: 'Kronos Compiler Plugin API Docs'},
            copy: {zh: '插件模块的扩展点、生成逻辑和内部 API 参考。', en: 'Extension points, generation logic and internal APIs for the plugin module.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-compiler-plugin/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Codegen API 文档', en: 'Kronos Codegen API Docs'},
            copy: {zh: '数据库结构读取、代码生成配置和模板相关 API。', en: 'Database schema reading, code-generation configuration and template APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-codegen/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Logging API 文档', en: 'Kronos Logging API Docs'},
            copy: {zh: '日志适配器、日志任务和运行时日志配置 API。', en: 'Logging adapters, logging tasks and runtime logging configuration APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-logging/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Syntax API 文档', en: 'Kronos Syntax API Docs'},
            copy: {zh: 'SQL 语法校验和语句遍历相关 API。', en: 'SQL syntax validation and statement traversal APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-syntax/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Maven Plugin API 文档', en: 'Kronos Maven Plugin API Docs'},
            copy: {zh: 'Maven 编译器插件接入和配置 API。', en: 'Maven compiler-plugin integration and configuration APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-maven-plugin/index.html'
        },
        {
            label: 'API',
            title: {zh: 'Kronos Gradle Plugin API 文档', en: 'Kronos Gradle Plugin API Docs'},
            copy: {zh: 'Gradle 插件注册、配置和编译器插件接入 API。', en: 'Gradle plugin registration, configuration and compiler-plugin integration APIs.'},
            action: {zh: '打开 API', en: 'Open API'},
            href: '/api/kronos-gradle-plugin/index.html'
        }
    ];

    constructor(public appService: AppService) {
    }

    get language(): string {
        return this.appService.language;
    }

    get isZh(): boolean {
        return this.language === 'zh-CN';
    }

    text(value: LocalizedText): string {
        return this.isZh ? value.zh : value.en;
    }

    highlight(line: string): CodeToken[] {
        if (!line) {
            return [{text: '\u00a0', kind: 'plain'}];
        }

        const tokens: CodeToken[] = [];
        const pattern = /(@[A-Za-z_][\w.]*|"[^"]*"|\/\/.*|\b\d+(?:\.\d+)?\b|\b[A-Z][A-Za-z0-9_]*\b|\b[a-z_][A-Za-z0-9_]*\b|[{}()[\].,:?<>+\-*/=!&|]+)/g;
        let cursor = 0;
        let match: RegExpExecArray | null;

        while ((match = pattern.exec(line)) !== null) {
            if (match.index > cursor) {
                tokens.push({text: line.slice(cursor, match.index), kind: 'plain'});
            }

            const text = match[0];
            let kind = 'plain';
            if (text.startsWith('//')) {
                kind = 'comment';
            } else if (text.startsWith('@')) {
                kind = 'annotation';
            } else if (text.startsWith('"')) {
                kind = 'string';
            } else if (/^\d/.test(text)) {
                kind = 'number';
            } else if (KEYWORDS.has(text)) {
                kind = 'keyword';
            } else if (/^[A-Z]/.test(text)) {
                kind = 'type';
            } else if (/^[{}()[\].,:?<>+\-*/=!&|]+$/.test(text)) {
                kind = 'operator';
            }

            tokens.push({text, kind});
            cursor = pattern.lastIndex;
        }

        if (cursor < line.length) {
            tokens.push({text: line.slice(cursor), kind: 'plain'});
        }

        return tokens;
    }

    docRoute(path: string): string {
        return `/documentation/${this.language}/${path}`;
    }

    get docsUrl(): string {
        return this.docRoute('getting-started/introduce');
    }

    get quickStartUrl(): string {
        return this.docRoute('getting-started/quick-start');
    }

    get databaseOperationUrl(): string {
        return this.docRoute('mutation/insert');
    }

    get advancedUrl(): string {
        return this.docRoute('advanced/cascade');
    }

    get pluginUrl(): string {
        return this.docRoute('database/custom-wrapper');
    }
}
