import {Component, ElementRef, effect, input, signal} from '@angular/core';
import {RouterLink} from '@angular/router';
import {LanguageSwitchComponent} from '../../../components/language-switch/language-switch.component';
import {SiteSearchComponent} from '../../../components/site-search/site-search.component';
import {AppService} from '../../../app.service';

/** Shared by the homepage and blog. Search and locale follow the application's active language. */
@Component({
    selector: 'kronos-site-header',
    standalone: true,
    imports: [RouterLink, LanguageSwitchComponent, SiteSearchComponent],
    templateUrl: './site-header.component.html',
    styleUrl: './site-header.component.css'
})
export class SiteHeaderComponent {
    readonly active = input.required<'home' | 'blog' | '404'>();
    readonly apiUrl = input.required<string>();
    readonly menuOpen = signal(false);

    constructor(private readonly app: AppService, host: ElementRef<HTMLElement>) {
        // Keep document listeners active only while the mobile menu is expanded.
        effect(cleanup => {
            if (!this.menuOpen()) return;
            const element = host.nativeElement;
            const outside = (event: Event) => {
                if (!event.composedPath().includes(element)) this.closeMenu();
            };
            const document = element.ownerDocument;
            document.addEventListener('pointerdown', outside);
            document.addEventListener('focusin', outside);
            cleanup(() => {
                document.removeEventListener('pointerdown', outside);
                document.removeEventListener('focusin', outside);
            });
        });
    }

    get isZh(): boolean {
        return this.app.language === 'zh-CN';
    }

    docRoute(path: string): string {
        return `/documentation/${this.app.language}/${path}`;
    }

    closeMenu(toggle?: HTMLButtonElement): void {
        if (this.menuOpen()) {
            this.menuOpen.set(false);
            toggle?.focus();
        }
    }
}
