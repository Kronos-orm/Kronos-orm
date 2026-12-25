import {afterNextRender, ChangeDetectionStrategy, Component, computed, ElementRef, inject, Injector, input, signal, viewChild} from '@angular/core';
import {RouterLink} from '@angular/router';
import {Field, HomeCodeComponent} from './home-code.component';

const USERS = [{id: 1, name: 'Ada'}, {id: 2, name: 'Lin'}];
const ORDERS = [
    {id: 101, userId: 1, amount: 18},
    {id: 102, userId: 1, amount: 42},
    {id: 103, userId: 2, amount: 56}
];
const GUIDES = {
    model: {id: 'model', zh: '实体映射', en: 'Mapping', route: 'mapping/kpojo'},
    select: {id: 'select', zh: '条件查询', en: 'Select', route: 'query/select'},
    join: {id: 'join', zh: '关联查询', en: 'Join', route: 'query/join'},
    group: {id: 'group', zh: '分组聚合', en: 'Aggregation', route: 'query/sorting-pagination-aggregation'},
    write: {id: 'write', zh: '事务写入', en: 'Transactions', route: 'database/transactions'}
} as const;

type Order = typeof ORDERS[number];
type Transaction = {order: Order; status: 'pending' | 'committed' | 'rolledBack'};
type Column = {key: Field; name: string};
type Scene = {kotlin: string[]; sql: string[]; columns: Column[]; rows: (string | number)[][]};

const ID: Column = {key: 'id', name: 'id'};
const OWNER: Column = {key: 'uid', name: 'user_id'};
const AMOUNT: Column = {key: 'amount', name: 'amount'};
const NAME: Column = {key: 'name', name: 'name'};

function model(table: 'users' | 'orders', orders: Order[]): Scene {
    const users = table === 'users';
    const type = users ? 'User' : 'Order';
    return {
        kotlin: [
            `@Table("${table}")`,
            `data class ${type}(`,
            '    @PrimaryKey(identity = true)',
            '    val id: Int? = null,',
            ...(users ? ['    val name: String? = null'] : [
                '    @Column("user_id")',
                '    val userId: Int? = null,',
                '    val amount: Int? = null'
            ]),
            ') : KPojo',
            '',
            `wrapper.schema.createTable(${type}())`
        ],
        sql: [
            `CREATE TABLE ${table} (`,
            '    id INT AUTO_INCREMENT PRIMARY KEY,',
            ...(users ? ['    name VARCHAR(255)'] : ['    user_id INT,', '    amount INT']),
            ')'
        ],
        columns: users ? [ID, NAME] : [ID, OWNER, AMOUNT],
        rows: users ? USERS.map(user => [user.id, user.name]) : orders.map(o => [o.id, o.userId, o.amount])
    };
}

/** Keep the SQL, code and visible rows derived from one in-memory order book. */
@Component({
    selector: 'kronos-query-example',
    imports: [HomeCodeComponent, RouterLink],
    changeDetection: ChangeDetectionStrategy.OnPush,
    templateUrl: './query-example.component.html',
    styleUrl: './query-example.component.css'
})
export class QueryExampleComponent {
    readonly isZh = input.required<boolean>();
    readonly users = USERS;
    readonly user = signal(USERS[0]);
    readonly step = signal<(typeof GUIDES)[keyof typeof GUIDES]>(GUIDES.join);
    readonly revision = signal(0);
    readonly field = signal<Field>('uid');
    readonly table = signal<'users' | 'orders'>('orders');
    readonly amount = signal(24);
    readonly validAmount = computed(() => Number.isInteger(this.amount()) && this.amount() > 0 && this.amount() <= 9999);
    readonly amountText = computed(() => Number.isNaN(this.amount()) ? '' : String(this.amount()));
    readonly transaction = signal<Transaction | null>(null);
    readonly pending = computed(() => this.transaction()?.status === 'pending');
    private readonly committed = signal(ORDERS);
    private readonly injector = inject(Injector);
    private readonly entry = viewChild.required<ElementRef<HTMLElement>>('entry');
    private nextId = 104;

    // The draft is visible to the current transaction only. It never mutates the initial demo data.
    readonly orders = computed(() => {
        const tx = this.transaction();
        return tx?.status === 'pending' ? [tx.order, ...this.committed()] : this.committed();
    });
    readonly selectedOrders = computed(() => this.orders().filter(order => order.userId === this.user().id));
    readonly total = computed(() => this.selectedOrders().reduce((sum, order) => sum + order.amount, 0));
    readonly userKey = computed(() => this.step().id === 'model' && this.table() === 'users' ? 'id' : 'uid');

    private show(id: keyof typeof GUIDES, field: Field): void {
        this.step.set(GUIDES[id]);
        this.field.set(field);
        this.revision.update(n => n + 1);
    }

    showTable(table: 'users' | 'orders'): void {
        this.table.set(table);
        this.show('model', table === 'users' ? 'name' : 'uid');
    }

    join(user = this.user()): void {
        this.user.set(user);
        this.show('join', 'uid');
    }

    selectOrders(order: Order): void {
        this.user.set(USERS.find(user => user.id === order.userId)!);
        this.show('select', 'amount');
    }

    aggregate(): void {
        if (this.step().id === 'group') this.join();
        else this.show('group', 'amount');
    }

    /** When the form switches to transaction actions, keep keyboard focus in the same row. */
    private focusEntry(): void {
        afterNextRender(() => {
            const controls = this.entry().nativeElement;
            controls.querySelector<HTMLElement>('.rollback, .add-order')?.focus({preventScroll: true});
        }, {injector: this.injector});
    }

    addOrder(): void {
        if (this.pending() || !this.validAmount()) return;
        const order = {id: this.nextId++, userId: this.user().id, amount: this.amount()};
        this.transaction.set({order, status: 'pending'});
        this.show('write', 'amount');
        this.focusEntry();
    }

    /** A rollback discards only this pending row, including after earlier successful writes. */
    finish(status: 'committed' | 'rolledBack'): void {
        const tx = this.transaction();
        if (tx?.status !== 'pending') return;
        if (status === 'committed') this.committed.update(orders => [tx.order, ...orders]);
        this.transaction.set({...tx, status});
        this.show('write', 'amount');
        this.focusEntry();
    }

    reset(): void {
        this.transaction.set(null);
        this.committed.set(ORDERS);
        this.amount.set(24);
        this.nextId = 104;
        this.join(USERS[0]);
    }

    readonly scene = computed<Scene>(() => {
        const user = this.user();
        const orders = this.selectedOrders();
        switch (this.step().id) {
            case 'model':
                return model(this.table(), this.orders());
            case 'select':
                return {
                    kotlin: [
                        'val rows = Order()',
                        '    .select { [it.id, it.amount] }',
                        '    .where { it.userId == ' + user.id + ' }',
                        '    .toList()'
                    ],
                    sql: [
                        'SELECT id, amount',
                        'FROM orders',
                        'WHERE user_id = ' + user.id
                    ],
                    columns: [ID, AMOUNT],
                    rows: orders.map(o => [o.id, o.amount])
                };
            case 'join':
                return {
                    kotlin: [
                        'val rows = User().join(Order()) { u, o ->',
                        '    innerJoin { u.id == o.userId }',
                        '        .select {',
                        '            [u.id.alias("uid"),',
                        '             u.name, o.amount]',
                        '        }',
                        '        .where { u.id == ' + user.id + ' }',
                        '}.toList()'
                    ],
                    sql: [
                        'SELECT u.id AS uid, u.name, o.amount',
                        'FROM users u',
                        'INNER JOIN orders o ON u.id = o.user_id',
                        'WHERE u.id = ' + user.id
                    ],
                    columns: [{key: 'uid', name: 'uid'}, NAME, AMOUNT],
                    rows: orders.map(o => [user.id, user.name, o.amount])
                };
            case 'group':
                return {
                    kotlin: [
                        'val totals = Order()',
                        '    .select {',
                        '        [it.userId,',
                        '         sum(it.amount).alias("total")]',
                        '    }',
                        '    .where { it.userId == ' + user.id + ' }',
                        '    .groupBy { it.userId }',
                        '    .toList()'
                    ],
                    sql: [
                        'SELECT user_id, SUM(amount) AS total',
                        'FROM orders',
                        'WHERE user_id = ' + user.id,
                        'GROUP BY user_id'
                    ],
                    columns: [{key: 'uid', name: 'userId'}, {key: 'amount', name: 'total'}],
                    rows: [[user.id, this.total()]]
                };
            case 'write': {
                const {order, status} = this.transaction()!;
                return {
                    kotlin: [
                        'Kronos.transact {',
                        '    Order(',
                        '        userId = ' + order.userId + ',',
                        '        amount = ' + order.amount,
                        '    ).insert().execute()',
                        ...(status === 'rolledBack' ? ['    error("Cancel order")'] : []),
                        '}'
                    ],
                    sql: [
                        'START TRANSACTION;',
                        'INSERT INTO orders (user_id, amount)',
                        `VALUES (${order.userId}, ${order.amount});`,
                        ...(status === 'pending' ? [] : [status === 'committed' ? 'COMMIT;' : 'ROLLBACK;'])
                    ],
                    columns: [ID, OWNER, AMOUNT],
                    rows: orders.map(o => [o.id, o.userId, o.amount])
                };
            }
        }
    });
}
