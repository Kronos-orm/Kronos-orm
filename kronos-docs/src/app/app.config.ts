import {provideHttpClient, withInterceptorsFromDi, withFetch} from "@angular/common/http";
import {ApplicationConfig, isDevMode} from '@angular/core';
import {provideRouter, withHashLocation, withInMemoryScrolling} from '@angular/router';
import {routes} from './app.routes';
import {provideAnimationsAsync} from "@angular/platform-browser/animations/async";
import {provideTransloco} from "@jsverse/transloco";
import {TranslocoHttpLoader} from "./TranslocoHttpLoader";
import {MARKED_OPTIONS, provideMarkdown} from "ngx-markdown";

export const appConfig: ApplicationConfig = {
    providers: [
        provideAnimationsAsync(),
        provideRouter(routes, withInMemoryScrolling({
            scrollPositionRestoration: "enabled",
            anchorScrolling: "enabled",
        }), withHashLocation()),
        provideHttpClient(withInterceptorsFromDi(), withFetch()),
        provideTransloco({
            config: {
                availableLangs: ['en', 'zh-CN'],
                defaultLang: 'en',
                // Remove this option if your application doesn't support changing language in runtime.
                reRenderOnLangChange: true,
                prodMode: !isDevMode(),
            },
            loader: TranslocoHttpLoader
        }),
        provideMarkdown({
            markedOptions: {
                provide: MARKED_OPTIONS,
                useValue: {
                    gfm: true,
                    breaks: false,
                    pedantic: false,
                },
            }
        })
    ]
};
