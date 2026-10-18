/**
 * Короткий A/B-прогон на выделенном локальном стенде с тестовыми данными.
 * Запустить один раз с одной репликой каталога и ещё раз с двумя.
 * Каждая фаза даёт заданное число запусков, включая 2% новых заказов.
 */
import { randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";

const endpoint = new URL(process.env.GATEWAY_URL ?? "http://localhost:13080");
if (!["localhost", "127.0.0.1"].includes(endpoint.hostname)) {
  throw new Error("Сценарий создаёт тестовые заказы и предназначен для локального стенда");
}

const seconds = Number(process.env.BENCH_SECONDS ?? 20);
if (!Number.isInteger(seconds) || seconds < 5 || seconds > 1200) {
  throw new Error("BENCH_SECONDS должен быть целым числом от 5 до 1200");
}

const address = { text: "Москва, Арбат, 10", latitude: 55.7495, longitude: 37.5916 };
const find = `query($latitude: Float!, $longitude: Float!) {
  restaurantsNearby(latitude: $latitude, longitude: $longitude) { id name minOrderAmount }
}`;
const menu = `query($id: ID!) {
  menu(restaurantId: $id) { categories { items { id price optionGroups { id } } } }
}`;
const place = `mutation($input: PlaceOrderInput!) {
  placeOrder(input: $input) { replayed order { id orderNumber status } }
}`;

async function post(path, body, token) {
  const response = await fetch(new URL(path, endpoint), {
    method: "POST",
    headers: {
      "content-type": "application/json",
      ...(token ? { authorization: `Bearer ${token}` } : {}),
    },
    signal: AbortSignal.timeout(6000),
    body: JSON.stringify(body),
  });
  if (!response.ok) throw new Error(`HTTP ${response.status} ${path}`);
  const output = await response.json();
  if (output.errors?.length) throw new Error(output.errors[0].message);
  return output;
}

const graphql = (query, variables, token) => post("/graphql", { query, variables }, token);
const { accessToken } = await post("/auth/login", {
  username: process.env.CLIENT_LOGIN ?? "client@food.local",
  password: process.env.CLIENT_PASSWORD ?? "client",
});
const search = { latitude: address.latitude, longitude: address.longitude };
const { data } = await graphql(find, search);
const restaurants = data.restaurantsNearby.slice(0, 8);
if (restaurants.length === 0) throw new Error("Нет ресторанов для тестового адреса");

async function fixture() {
  for (const restaurant of restaurants) {
    const result = await graphql(menu, { id: restaurant.id });
    const simple = result.data.menu.categories
      .flatMap((category) => category.items)
      .find((item) => item.price > 0 && item.optionGroups.length === 0);
    if (!simple) continue;
    const input = {
      address,
      restaurantId: restaurant.id,
      items: [
        {
          itemId: simple.id,
          quantity: Math.max(1, Math.ceil(restaurant.minOrderAmount / simple.price)),
        },
      ],
    };
    try {
      await graphql(place, { input: { ...input, idempotencyKey: randomUUID() } }, accessToken);
      return input;
    } catch (error) {
      console.error(`Пропускаем ${restaurant.name}: ${error.message}`);
    }
  }
  throw new Error("Нет открытого ресторана с подходящим блюдом");
}

const input = await fixture();

function summarize(samples, errors) {
  const sorted = samples.sort((left, right) => left - right);
  return {
    completed: sorted.length,
    errors: errors.length,
    p95Ms: sorted.length ? Number(sorted[Math.ceil(sorted.length * 0.95) - 1].toFixed(1)) : null,
    firstErrors: [...new Set(errors)].slice(0, 3),
  };
}

async function phase(rate, duration) {
  const samples = { catalog: [], checkout: [] };
  const errors = { catalog: [], checkout: [] };
  const outstanding = new Set();
  const started = performance.now();
  let lastDispatchAt = started;
  for (let index = 0; index < rate * duration; index += 1) {
    const wait = started + (index * 1000) / rate - performance.now();
    if (wait >= 1) await sleep(wait);
    const kind = index % 50 === 49 ? "checkout" : "catalog";
    const requestStarted = performance.now();
    lastDispatchAt = requestStarted;
    const restaurant = restaurants[index % restaurants.length];
    const request =
      kind === "checkout"
        ? graphql(place, { input: { ...input, idempotencyKey: randomUUID() } }, accessToken)
        : index % 4 === 0
          ? graphql(find, search)
          : graphql(menu, { id: restaurant.id });
    const task = request
      .then(() => samples[kind].push(performance.now() - requestStarted))
      .catch((error) => errors[kind].push(error.message))
      .finally(() => outstanding.delete(task));
    outstanding.add(task);
  }
  await Promise.all(outstanding);
  return {
    rate,
    duration,
    actualDispatchRps: Number(((rate * duration * 1000) / (lastDispatchAt - started)).toFixed(1)),
    catalog: summarize(samples.catalog, errors.catalog),
    checkout: summarize(samples.checkout, errors.checkout),
  };
}

await phase(25, 5);
const base = await phase(50, seconds);
const peak = await phase(250, seconds);
console.log(JSON.stringify({ label: process.env.BENCH_LABEL ?? "stand", base, peak }, null, 2));
if ([base, peak].some((phase) => phase.catalog.errors || phase.checkout.errors))
  process.exitCode = 1;
