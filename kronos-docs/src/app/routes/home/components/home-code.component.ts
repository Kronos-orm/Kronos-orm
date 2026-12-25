import {ChangeDetectionStrategy, Component, OnDestroy, computed, input, output, signal} from '@angular/core';

export type Field = 'uid' | 'name' | 'amount' | 'id';
type Token = {text: string; kind: string; field?: Field};

function relatedColumn(text: string, line: string, start: number): Field | undefined {
    if (text === 'id') return line.slice(0, start).endsWith('u.') ? 'uid' : 'id';
    switch (text) {
        case 'userId': case 'user_id': case '"user_id"': case 'uid': case '"uid"': return 'uid';
        case 'name': return 'name';
        case 'total': case '"total"': case 'amount': return 'amount';
        default: return undefined;
    }
}

const KEYWORDS = new Set([
    'data', 'class', 'val', 'var', 'fun', 'true', 'false', 'null', 'object',
    'interface', 'return', 'by', 'in', 'as', 'SELECT', 'FROM', 'WHERE', 'AS'
]);

/** Small display tokenizer for the site's own examples. Angular escapes every fragment. */
function tokenize(line: string): Token[] {
    const tokens: Token[] = [];
    const pattern = /(@[\w.]+|"[^"]*"|'[^']*'|`[^`]*`|\/\/.*|\b\d+(?:\.\d+)?\b|\b[a-zA-Z_]\w*\b|[{}()[\].,:?<>+\-*/=!&|]+)/g;
    let cursor = 0;
    for (const match of line.matchAll(pattern)) {
        const start = match.index;
        if (start > cursor) tokens.push({text: line.slice(cursor, start), kind: 'plain'});
        const text = match[0];
        let kind = 'plain';
        if (text.startsWith('//')) kind = 'comment';
        else if (text.startsWith('@')) kind = 'annotation';
        else if (/^["'`]/.test(text)) kind = 'string';
        else if (/^\d/.test(text)) kind = 'number';
        else if (KEYWORDS.has(text)) kind = 'keyword';
        else if (/^[A-Z]/.test(text)) kind = 'type';
        else if (line[start + text.length] === '(' || line[start + text.length] === ' ') {
            if (line[start - 1] === '.') kind = 'property';
        }
        tokens.push({text, kind, field: relatedColumn(text, line, start)});
        cursor = start + text.length;
    }
    if (cursor < line.length) tokens.push({text: line.slice(cursor), kind: 'plain'});
    return tokens;
}

@Component({
    selector: 'kronos-home-code',
    standalone: true,
    changeDetection: ChangeDetectionStrategy.OnPush,
    template: `
        <div class="code-head">
            <span>{{ filename() }}</span>
            <button type="button" (click)="copy()"
                    [attr.aria-label]="(isZh() ? '复制 ' : 'Copy ') + filename()">
                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                     stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    @if (status() === 'copied') {
                        <path d="M3 12l6 6L21 6"/>
                    } @else {
                        <rect x="8" y="8" width="13" height="13" rx="2"/>
                        <path d="M4 16a1 1 0 0 1-1-1V5a2 2 0 0 1 2-2h10a1 1 0 0 1 1 1"/>
                    }
                </svg>
                <span aria-live="polite">
                    @switch (status()) {
                        @case ('copied') { {{ isZh() ? '已复制' : 'Copied' }} }
                        @case ('error') { {{ isZh() ? '请手动复制' : 'Copy manually' }} }
                        @default { {{ isZh() ? '复制' : 'Copy' }} }
                    }
                </span>
            </button>
        </div>
        <pre tabindex="0" [attr.aria-label]="filename()"><code>@for (line of lines(); track $index) {<span class="line">@for (token of line; track $index) {@if (activeField() && token.field; as key) {<button class="token" [class.active]="activeField() === key" type="button" (pointerenter)="fieldChange.emit(key)" (focus)="fieldChange.emit(key)" (click)="fieldChange.emit(key)">{{ token.text }}</button>} @else {<span [class]="token.kind">{{ token.text }}</span>}}</span>}</code></pre>
    `,
    styleUrl: './home-code.component.css'
})
export class HomeCodeComponent implements OnDestroy {
    readonly code = input.required<readonly string[]>();
    readonly filename = input.required<string>();
    readonly isZh = input.required<boolean>();
    readonly activeField = input<Field>();
    readonly fieldChange = output<Field>();
    // Tokenize only when this particular snippet changes.
    readonly lines = computed(() => this.code().map(tokenize));
    private readonly feedback = signal<{code: readonly string[]; value: 'copied' | 'error'} | null>(null);
    readonly status = computed(() => this.feedback()?.code === this.code() ? this.feedback()?.value : null);
    private timer?: ReturnType<typeof setTimeout>;

    async copy(): Promise<void> {
        const code = this.code();
        try {
            await navigator.clipboard.writeText(code.join('\n'));
            this.feedback.set({code, value: 'copied'});
        } catch {
            this.feedback.set({code, value: 'error'});
        }
        clearTimeout(this.timer);
        this.timer = setTimeout(() => this.feedback.set(null), 2000);
    }

    ngOnDestroy(): void {
        clearTimeout(this.timer);
    }
}
