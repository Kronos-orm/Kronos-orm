/* eslint-disable @lwc/lwc/no-restricted-browser-globals-during-ssr, es-x/no-accessor-properties, es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-nullish-coalescing-operators, es-x/no-optional-chaining -- Angular 22 targets ES2022, client-only code. */
import {afterNextRender, Component, ElementRef, inject, Injector, viewChild} from '@angular/core';
import {RouterLink, RouterLinkActive, RouterOutlet} from '@angular/router';
import {NgDocRootComponent, NgDocSearchComponent, NgDocThemeToggleComponent} from '@ng-doc/app';
import {NgDocSidebarService} from '@ng-doc/app/services/sidebar';
import {AppService} from '../../app.service';
import {KronosNgDocSidebarComponent} from '../../components/kronos-ng-doc-sidebar/kronos-ng-doc-sidebar.component';
import {LanguageSwitchComponent} from '../../components/language-switch/language-switch.component';
import {WikiComponent} from '../../components/wiki.component';
import {CopyMarkdownComponent} from './copy-markdown.component';
import {DocumentationThemeDirective} from './documentation-theme.directive';
import {NgDocLinksDirective} from './ng-doc-links.directive';

@Component({
    selector: 'app-documentation',
    standalone: true,
    imports: [
        RouterLink, RouterLinkActive, RouterOutlet, NgDocRootComponent, NgDocSearchComponent, NgDocThemeToggleComponent,
        NgDocLinksDirective, DocumentationThemeDirective, CopyMarkdownComponent,
        KronosNgDocSidebarComponent, WikiComponent, LanguageSwitchComponent
    ],
    templateUrl: './documentation.component.html',
    styleUrl: './documentation.component.css'
})
export class DocumentationComponent {
    protected readonly wikiMode = typeof window !== 'undefined' && window.self !== window.parent;
    protected readonly elementRef = inject<ElementRef<HTMLElement>>(ElementRef);
    protected readonly app = inject(AppService);
    private readonly sidebarService = inject(NgDocSidebarService);
    private readonly injector = inject(Injector);
    private readonly outlineButton = viewChild<ElementRef<HTMLButtonElement>>('outlineButton');
    public sidebarCollapsed = false;
    protected outlineOpen = false;

    /** On narrow screens reuse NgDoc's actual headings, current location and anchor links. */
    protected toggleOutline(event: Event): void {
        event.stopPropagation();
        this.outlineOpen = !this.outlineOpen;
        if (!this.outlineOpen) return;
        afterNextRender(() => {
            const toc = this.elementRef.nativeElement.querySelector('ng-doc-toc');
            const link = toc?.querySelector<HTMLAnchorElement>('a[aria-current]') ?? toc?.querySelector<HTMLAnchorElement>('a');
            link?.focus({preventScroll: true});
        }, {injector: this.injector});
    }

    protected dismissOutline(): void {
        if (!this.outlineOpen) return;
        this.outlineOpen = false;
        this.outlineButton()?.nativeElement.focus({preventScroll: true});
    }

    protected get chinese(): boolean {
        return this.app.language === 'zh-CN';
    }

    protected get sidebarOpen(): boolean {
        return this.sidebarService.isMobile ? this.sidebarService.expandedState() : !this.sidebarCollapsed;
    }

    public get sidebarToggleTooltip(): string {
        if (this.sidebarService.isMobile) {
            return this.chinese ? (this.sidebarOpen ? '关闭侧栏' : '打开侧栏') : (this.sidebarOpen ? 'Close sidebar' : 'Open sidebar');
        }
        return this.chinese ? (this.sidebarCollapsed ? '显示侧栏' : '隐藏侧栏') : (this.sidebarCollapsed ? 'Show sidebar' : 'Hide sidebar');
    }

    public toggleSidebar(): void {
        if (this.sidebarService.isMobile) {
            this.sidebarService.toggle();
            return;
        }
        this.sidebarCollapsed = !this.sidebarCollapsed;
    }
}
