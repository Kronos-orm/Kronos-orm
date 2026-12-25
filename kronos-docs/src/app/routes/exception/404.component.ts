/* eslint-disable es-x/no-accessor-properties, es-x/no-class-fields -- Angular 22 targets ES2022. */
import {Component, inject} from '@angular/core';
import {RouterLink} from '@angular/router';
import {AppService} from '../../app.service';
import {SiteHeaderComponent} from '../home/components/site-header.component';

@Component({
    selector: 'exception-404',
    imports: [RouterLink, SiteHeaderComponent],
    template: `
        <kronos-site-header active="404" apiUrl="/api/kronos-core/index.html" />
        <main>
            <code>404 &nbsp; / &nbsp; 0 rows</code>
            <h1>{{ zh ? '找不到这个页面' : 'Page not found' }}</h1>
            <p>{{ zh ? '按 / 搜索文档，或从这里继续浏览' : 'Press / to search the documentation or follow a link below.' }}</p>
            <a routerLink="/home">{{ zh ? '返回首页' : 'Back home' }} ↗</a>
            <a [routerLink]="'/documentation/' + app.language + '/getting-started/introduce'">
                {{ zh ? '打开文档' : 'Open docs' }} ↗
            </a>
        </main>
    `,
    styles: [`
        :host { display:block; min-height:100dvh; color:#f6f7ef; background:#050606; }
        main { max-width:70rem; padding:clamp(80px,16vh,200px) 6vw; margin:auto; }
        code, a { color:#dfff67; }
        h1 { font-size:clamp(32px,6vw,78px); letter-spacing:-.04em; color:inherit; }
        p { color:#bdc2bb; margin-bottom:42px; }
        a { display:inline-flex; margin:0 24px 8px 0; padding:8px 0; border-bottom:1px solid currentColor; }
    `]
})
export class Exception404Component {
    protected readonly app = inject(AppService);
    protected get zh(): boolean { return this.app.language === 'zh-CN'; }
}
