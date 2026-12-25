/* eslint-disable es-x/no-arrow-functions, es-x/no-optional-chaining -- Angular 22 targets ES2022. */
import {Directive, DestroyRef, effect, inject} from '@angular/core';
import {NgDocThemeService} from '@ng-doc/app/services/theme';
import {DOCUMENT} from '@angular/common';

/** Keep NgDoc's theme, embedded charts and page controls aligned while the documentation is open. */
@Directive({selector: '[kronosDocumentationTheme]', standalone: true})
export class DocumentationThemeDirective {
    public constructor() {
        const document = inject(DOCUMENT);
        const media = document.defaultView?.matchMedia('(prefers-color-scheme: dark)');
        const theme = inject(NgDocThemeService);
        const apply = (): void => {
            const selected = theme.theme();
            document.documentElement.classList.toggle('dark', selected === 'dark' || selected === 'auto' && !!media?.matches);
        };
        effect(apply);
        media?.addEventListener('change', apply);
        inject(DestroyRef).onDestroy(() => {
            media?.removeEventListener('change', apply);
            document.documentElement.classList.add('dark');
        });
    }
}
