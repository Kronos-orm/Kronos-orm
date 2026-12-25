/* eslint-disable es-x/no-accessor-properties, es-x/no-class-fields -- Angular 22 targets ES2022. */
import {Component, inject} from '@angular/core';
import {AppService} from '../../app.service';
import {isLocale} from '../../locale/locale-policy';

/** The native picker owns focus, keyboard selection and dismissal, including in mobile toolbars. */
@Component({
    selector: 'kronos-language-switch',
    standalone: true,
    templateUrl: './language-switch.component.html',
    styleUrl: './language-switch.component.css'
})
export class LanguageSwitchComponent {
    private readonly app = inject(AppService);

    protected get language(): string {
        return this.app.language;
    }

    protected setLanguage(value: string): void {
        if (isLocale(value) && value !== this.language) this.app.language = value;
    }
}
