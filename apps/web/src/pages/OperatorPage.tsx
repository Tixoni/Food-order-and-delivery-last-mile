import { gql, useMutation, useQuery } from "@apollo/client";
import { useState, type FormEvent } from "react";
import { errorText } from "../api/client";
import { ORDER, type Order, type OrderTransition } from "../api/queries";
import { formatMoney, parseMoney } from "../components/money";
import { formatTime, isFinished, statusText } from "../components/orderStatus";

const PAGE_SIZE = 25;

const OPERATOR_ORDERS = gql`
  query OperatorOrders($number: Int, $attention: Boolean!, $limit: Int!, $offset: Int!) {
    operatorOrders(number: $number, attention: $attention, limit: $limit, offset: $offset) {
      attentionReason
      order {
        id
        orderNumber
        status
        placedAt
        amounts {
          total
        }
      }
    }
  }
`;

const CANCEL_BY_OPERATOR = gql`
  mutation CancelByOperator($id: ID!, $reason: String!, $refundAmount: Int) {
    cancelOrderByOperator(id: $id, reason: $reason, refundAmount: $refundAmount) {
      id
      status
      cancelledAt
      cancelReason
      cancelComment
    }
  }
`;

interface QueueItem {
  order: Pick<Order, "id" | "orderNumber" | "status" | "placedAt" | "amounts">;
  attentionReason: string | null;
}

const ACTORS: Record<string, string> = {
  CUSTOMER: "Клиент",
  RESTAURANT: "Ресторан",
  COURIER: "Курьер",
  OPERATOR: "Оператор",
  SYSTEM: "Система",
};

function OrderDetails({ id, onCancelled }: { id: string; onCancelled: () => void }) {
  const details = useQuery<{ order: Order; orderTransitions: OrderTransition[] }>(ORDER, {
    variables: { id },
    fetchPolicy: "cache-and-network",
  });
  const [cancel, cancellation] = useMutation(CANCEL_BY_OPERATOR);
  const [reason, setReason] = useState("");
  const [refund, setRefund] = useState("");
  const [formError, setFormError] = useState("");
  const order = details.data?.order;

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!order) return;
    const amount = refund.trim() ? parseMoney(refund) : null;
    if (refund.trim() && (amount == null || amount > order.amounts.total)) {
      setFormError("Укажите сумму возврата от нуля до стоимости заказа.");
      return;
    }
    setFormError("");
    try {
      await cancel({ variables: { id, reason: reason.trim(), refundAmount: amount } });
      onCancelled();
      await details.refetch();
    } catch (error) {
      setFormError(errorText(error));
    }
  }

  return (
    <section className="card operator-details" aria-label="Детали заказа">
      {details.loading && !order && <p role="status">Загружаем заказ…</p>}
      {details.error && <p className="notice notice--error">{errorText(details.error)}</p>}
      {order && (
        <>
          <h2>Заказ №{order.orderNumber}</h2>
          <p>
            {statusText(order.status)} · {formatMoney(order.amounts.total)}
          </p>
          <p>
            {order.restaurant?.name ?? "Ресторан"} · {order.addressText}
          </p>
          {order.cancelComment && <p>{order.cancelComment}</p>}
          <h3>История статусов</h3>
          <ol className="operator-history">
            {details.data?.orderTransitions.map((transition, index) => (
              <li key={`${transition.at}-${index}`}>
                <strong>{statusText(transition.to)}</strong>
                <span className="item__note">
                  {formatTime(transition.at)} ·{" "}
                  {ACTORS[transition.actorType] ?? transition.actorType}
                  {transition.reason ? ` · ${transition.reason}` : ""}
                </span>
              </li>
            ))}
          </ol>
          {formError && (
            <p className="notice notice--error" role="alert">
              {formError}
            </p>
          )}
          {!isFinished(order.status) && (
            <form className="operator-form" onSubmit={(event) => void submit(event)}>
              <h3>Отмена заказа</h3>
              <label>
                Причина отмены
                <textarea
                  required
                  maxLength={500}
                  value={reason}
                  onChange={(event) => setReason(event.target.value)}
                />
              </label>
              <label>
                Частичный возврат, ₽
                <input
                  inputMode="decimal"
                  value={refund}
                  onChange={(event) => setRefund(event.target.value)}
                  placeholder="Пустое поле — полный возврат"
                />
              </label>
              <button
                className="button button--danger"
                disabled={cancellation.loading || !reason.trim()}
              >
                {cancellation.loading ? "Отменяем…" : "Отменить заказ"}
              </button>
            </form>
          )}
        </>
      )}
    </section>
  );
}

export function OperatorPage() {
  const [search, setSearch] = useState("");
  const [number, setNumber] = useState<number | null>(null);
  const [attention, setAttention] = useState(false);
  const [offset, setOffset] = useState(0);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const queue = useQuery<{ operatorOrders: QueueItem[] }>(OPERATOR_ORDERS, {
    variables: { number, attention, limit: PAGE_SIZE + 1, offset },
    fetchPolicy: "network-only",
  });
  const items = queue.data?.operatorOrders ?? [];

  function applySearch(event: FormEvent) {
    event.preventDefault();
    setNumber(search ? Number(search) : null);
    setOffset(0);
    setSelectedId(null);
  }

  return (
    <main className="page">
      <h1 className="page__title">Заказы поддержки</h1>
      <form className="operator-filters" aria-label="Поиск заказов" onSubmit={applySearch}>
        <label>
          Номер заказа
          <input
            type="number"
            min={1}
            max={2147483647}
            step={1}
            value={search}
            onChange={(event) => setSearch(event.target.value)}
          />
        </label>
        <button className="button">Найти</button>
        <label className="operator-checkbox">
          <input
            type="checkbox"
            checked={attention}
            onChange={(event) => {
              setAttention(event.target.checked);
              setOffset(0);
              setSelectedId(null);
            }}
          />
          Требуют внимания
        </label>
      </form>
      <div className="operator-workspace">
        <section aria-label="Очередь заказов">
          {queue.loading && <p role="status">Загружаем очередь…</p>}
          {queue.error && <p className="notice notice--error">{errorText(queue.error)}</p>}
          {queue.data && items.length === 0 && <p>Заказы не найдены.</p>}
          <ul className="order-list">
            {items.slice(0, PAGE_SIZE).map(({ order, attentionReason }) => (
              <li key={order.id}>
                <button
                  type="button"
                  className="card operator-row"
                  aria-pressed={selectedId === order.id}
                  onClick={() => setSelectedId(order.id)}
                >
                  <strong>
                    №{order.orderNumber} · {statusText(order.status)}
                  </strong>
                  <span>
                    {formatMoney(order.amounts.total)} · {formatTime(order.placedAt)}
                  </span>
                  {attentionReason && (
                    <span className="badge badge--stopped">{attentionReason}</span>
                  )}
                </button>
              </li>
            ))}
          </ul>
          {(offset > 0 || items.length > PAGE_SIZE) && (
            <div className="operator-filters">
              <button
                className="button button--ghost"
                disabled={offset === 0 || queue.loading}
                onClick={() => setOffset(offset - PAGE_SIZE)}
              >
                Назад
              </button>
              <button
                className="button button--ghost"
                disabled={items.length <= PAGE_SIZE || queue.loading}
                onClick={() => setOffset(offset + PAGE_SIZE)}
              >
                Вперёд
              </button>
            </div>
          )}
        </section>
        {selectedId && (
          <OrderDetails key={selectedId} id={selectedId} onCancelled={() => void queue.refetch()} />
        )}
      </div>
    </main>
  );
}
