/* eslint-disable @salesforce/aura/ecma-intrinsics, es-x/no-accessor-properties, es-x/no-array-from, es-x/no-array-prototype-find, es-x/no-array-prototype-indexof, es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-nullish-coalescing-operators, es-x/no-optional-chaining, es-x/no-set, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs. */
import {Location} from '@angular/common';
import {httpResource} from '@angular/common/http';
import {ChangeDetectionStrategy, Component, computed, effect, ElementRef, inject, signal, viewChild} from '@angular/core';
import {toSignal} from '@angular/core/rxjs-interop';
import {ActivatedRoute, Router, RouterLink} from '@angular/router';
import {MarkdownComponent} from 'ngx-markdown';
import {AppService} from '../../app.service';
import {applicationRoute} from '../../application-links';
import {SiteHeaderComponent} from '../home/components/site-header.component';

interface LocalizedText {zh: string; en: string;}
interface BlogEntry {
    slug: string;
    published: string;
    title: LocalizedText;
    copy: LocalizedText;
    tag: LocalizedText;
}

@Component({
    selector: 'blog',
    imports: [RouterLink, MarkdownComponent, SiteHeaderComponent],
    templateUrl: './blog.component.html',
    standalone: true,
    styleUrl: './blog.component.css',
    changeDetection: ChangeDetectionStrategy.OnPush
})
export class BlogComponent {
    private readonly appService = inject(AppService);
    private readonly route = inject(ActivatedRoute);
    private readonly router = inject(Router);
    private readonly location = inject(Location);
    private readonly query = toSignal(this.route.queryParamMap, {initialValue: this.route.snapshot.queryParamMap});
    private observer?: IntersectionObserver;
    protected readonly headings = signal<{id: string; title: string; href: string}[]>([]);
    protected readonly tocOpen = signal(false);
    protected readonly activeSection = signal('');
    private readonly articleBody = viewChild<MarkdownComponent, ElementRef<HTMLElement>>('articleBody', {read: ElementRef});

    // Group entries by their first publication date, newest first. The Markdown owns each cover.
    public readonly blogs: readonly BlogEntry[] = [
        {
            slug: 'kotlin-multiplatform-support',
            published: '2026-11-29',
            title: {
                zh: 'Kotlin 多平台支持',
                en: 'Kotlin multiplatform support'
            },
            copy: {
                zh: '在 JVM、Android/JVM 和 Kotlin/Native 间共享模型与查询，并接入平台数据库连接。',
                en: 'Share models and queries across JVM, Android/JVM and Kotlin/Native, with platform database connections.'
            },
            tag: {
                zh: '多平台',
                en: 'Multiplatform'
            }
        },
        {
            slug: 'code-generation-support',
            published: '2026-11-29',
            title: {
                zh: 'Kronos 代码生成器',
                en: 'Code generation framework'
            },
            copy: {
                zh: '根据数据库表结构生成 Kotlin ORM 类和常用 Kotlin Class 的配置方式。',
                en: 'Generate Kotlin ORM classes and common Kotlin classes from database table structures.'
            },
            tag: {
                zh: '插件',
                en: 'Plugin'
            }
        },
        {
            slug: 'kefs-editor-support',
            published: '2026-11-29',
            title: {
                zh: '使用 KEFS 支持 Kronos 编辑器分析',
                en: 'Kronos editor support with KEFS'
            },
            copy: {
                zh: '让 IDEA K2 分析理解 Kronos 生成成员、生成投影和 DSL diagnostics。',
                en: 'Make IDEA K2 analysis understand Kronos generated members, generated projections, and DSL diagnostics.'
            },
            tag: {
                zh: 'IDE',
                en: 'IDE'
            }
        }
    ];

    protected readonly article = computed(() => this.blogs.find(item => item.slug === this.query().get('blog')));
    protected readonly nextArticle = computed(() => {
        const current = this.article();
        if (!current || this.blogs.length < 2) return undefined;
        return this.blogs[(this.blogs.indexOf(current) + 1) % this.blogs.length];
    });

    // An invalid slug never becomes a URL. On a language or article change the resource
    // cancels the previous request so a late response cannot replace the current article.
    protected readonly markdown = httpResource.text(() => {
        const entry = this.article();
        return entry ? `/assets/blogs/${this.appService.language}/${entry.slug}.md` : undefined;
    });
    protected readonly readMinutes = computed(() => {
        const text = this.markdown.value() ?? '';
        return Math.max(1, Math.ceil(this.isZh ? text.length / 650 : text.split(/\s+/).length / 220));
    });

    public constructor() {
        // Release the previous article's observer when switching translations or returning to the index.
        effect(onCleanup => {
            if (!this.articleBody()) {
                this.headings.set([]);
                this.tocOpen.set(false);
            }
            onCleanup(() => this.observer?.disconnect());
        });
    }

    protected get isZh(): boolean {
        return this.appService.language === 'zh-CN';
    }

    protected text(value: LocalizedText): string {
        return this.isZh ? value.zh : value.en;
    }

    /** Run once after Markdown rendering, including for an article opened at a deep link. */
    public prepareArticle(): void {
        const body = this.articleBody()?.nativeElement;
        if (!body) return;
        const used = new Set<string>();
        const sections = Array.from(body.querySelectorAll('h2'));
        const route = this.router.url.split('#')[0];
        this.headings.set(sections.map((heading, index) => {
            const title = heading.textContent?.trim() || '';
            const base = title.toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '-').replace(/^-|-$/g, '') || `section-${index + 1}`;
            let id = base;
            let suffix = 2;
            while (used.has(id)) id = `${base}-${suffix++}`;
            used.add(id);
            heading.id = id;
            return {id, title, href: this.location.prepareExternalUrl(`${route}#${encodeURIComponent(id)}`)};
        }));
        this.prepareLinks(body);
        this.prepareCode(body);
        this.trackSections(sections);
        // Router anchor scrolling may have run before the article's asynchronous HTTP load.
        sections.find(heading => heading.id === this.route.snapshot.fragment)?.scrollIntoView();
    }

    /** The default router scroll ignores CSS scroll-margin and hides headings under the sticky header. */
    protected async openSection(event: MouseEvent, id: string): Promise<void> {
        if (!this.isPrimaryClick(event)) return;
        event.preventDefault();
        this.tocOpen.set(false);
        const target = this.router.createUrlTree([], {
            relativeTo: this.route, queryParamsHandling: 'preserve', fragment: id
        });
        await this.router.navigateByUrl(target, {scroll: 'manual'});
        this.articleBody()?.nativeElement.ownerDocument.getElementById(id)?.scrollIntoView();
    }

    /** Observe heading crossings only. Avoid scroll handlers and repeated layout reads. */
    private trackSections(sections: HTMLHeadingElement[]): void {
        this.observer?.disconnect();
        this.activeSection.set('');
        if (!sections.length || typeof IntersectionObserver === 'undefined') return;
        const passed = new Set<Element>();
        this.observer = new IntersectionObserver(entries => {
            for (const entry of entries) {
                if (entry.boundingClientRect.top < (entry.rootBounds?.top ?? 128)) passed.add(entry.target);
                else passed.delete(entry.target);
            }
            const current = sections.reduce((id, heading) => passed.has(heading) ? heading.id : id, '');
            this.activeSection.set(current);
        }, {rootMargin: '-128px 0px 0px', threshold: 1});
        for (const heading of sections) this.observer.observe(heading);
    }

    private prepareLinks(body: HTMLElement): void {
        for (const link of Array.from(body.querySelectorAll('a[href]'))) {
            const href = link.getAttribute('href');
            if (!href) continue;
            const route = applicationRoute(href, location.origin, this.router.url);
            if (route) link.setAttribute('href', this.location.prepareExternalUrl(route));
            else if (/^https?:\/\//.test(href)) {
                link.setAttribute('target', '_blank');
                link.setAttribute('rel', 'noopener noreferrer');
            }
        }
    }

    private prepareCode(body: HTMLElement): void {
        for (const pre of Array.from(body.querySelectorAll('pre'))) {
            if (pre.parentElement?.classList.contains('article-code')) continue;
            const code = pre.querySelector('code');
            if (!code) continue;
            const wrapper = document.createElement('div');
            wrapper.className = 'article-code';
            const toolbar = document.createElement('div');
            toolbar.className = 'article-code-toolbar';
            const language = document.createElement('span');
            language.textContent = Array.from(code.classList).find(value => value.startsWith('language-'))?.slice(9) ?? 'code';
            const button = document.createElement('button');
            button.type = 'button';
            button.setAttribute('data-copy-code', '');
            button.textContent = this.isZh ? '复制代码' : 'Copy code';
            button.setAttribute('aria-live', 'polite');
            toolbar.append(language, button);
            pre.before(wrapper);
            wrapper.append(toolbar, pre);
        }
    }

    private isPrimaryClick(event: MouseEvent): boolean {
        return event.button === 0 && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey;
    }

    private async copyCode(button: HTMLButtonElement): Promise<void> {
        const code = button.closest('.article-code')?.querySelector('code')?.textContent;
        if (code == null) return;
        try {
            await navigator.clipboard.writeText(code);
            button.textContent = this.isZh ? '已复制' : 'Copied';
        } catch {
            button.textContent = this.isZh ? '复制失败' : 'Copy failed';
        }
    }

    /** Preserve native download and new-tab handling before handing internal links to Angular. */
    private articleRoute(target: Element): string | undefined {
        const link = target.closest<HTMLAnchorElement>('a[href]');
        if (!link || link.target === '_blank' || link.hasAttribute('download')) return undefined;
        const href = link.getAttribute('href');
        return href ? applicationRoute(href, location.origin, this.router.url) : undefined;
    }

    protected async onArticleClick(event: MouseEvent): Promise<void> {
        if (!(event.target instanceof Element)) return;
        const copy = event.target.closest<HTMLButtonElement>('button[data-copy-code]');
        if (copy) return this.copyCode(copy);
        if (!this.isPrimaryClick(event)) return;
        const route = this.articleRoute(event.target);
        if (!route) return;
        event.preventDefault();
        await this.router.navigateByUrl(route);
    }
}
