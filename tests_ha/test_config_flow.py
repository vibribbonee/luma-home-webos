"""Adding a TV or a Streamer from the setup form, on a fresh install."""
from unittest.mock import patch

from homeassistant.data_entry_flow import FlowResultType
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from custom_components.luma_home.const import DOMAIN


async def _start(hass, choice):
    assert await async_setup_component(hass, "homeassistant", {})
    result = await hass.config_entries.flow.async_init(DOMAIN, context={"source": "user"})
    assert result["type"] is FlowResultType.MENU
    return await hass.config_entries.flow.async_configure(result["flow_id"], {"next_step_id": choice})


async def test_add_a_webos_tv(hass):
    registry = er.async_get(hass)
    other = registry.async_get_or_create("media_player", "cast", "speaker-1")
    tv = registry.async_get_or_create("media_player", "webostv", "tv-1")
    result = await _start(hass, "webos")
    assert result["step_id"] == "webos"

    result = await hass.config_entries.flow.async_configure(result["flow_id"], {"tv_entity": other.entity_id})
    assert result["errors"] == {"tv_entity": "not_webostv"}, "only an LG webOS TV"

    with patch("custom_components.luma_home.async_setup_entry", return_value=True):
        result = await hass.config_entries.flow.async_configure(
            result["flow_id"], {"tv_entity": tv.entity_id, "name": "Living room"})
    assert result["type"] is FlowResultType.CREATE_ENTRY
    assert result["title"] == "Living room"
    assert result["data"]["tv_entity"] == tv.entity_id
    assert result["options"]["room"] == "Living room"

    # The same TV can't be added twice.
    result = await _start(hass, "webos")
    result = await hass.config_entries.flow.async_configure(result["flow_id"], {"tv_entity": tv.entity_id})
    assert result["type"] is FlowResultType.ABORT
    assert result["reason"] == "already_configured"


async def test_add_a_streamer_without_a_tv(hass):
    registry = er.async_get(hass)
    wrong = registry.async_get_or_create("remote", "broadlink", "ir-1")
    remote = registry.async_get_or_create("remote", "androidtv_remote", "streamer-1")
    result = await _start(hass, "streamer")
    assert result["step_id"] == "streamer"

    result = await hass.config_entries.flow.async_configure(result["flow_id"], {"streamer_remote": wrong.entity_id})
    assert result["errors"] == {"streamer_remote": "not_android_tv_remote"}

    with patch("custom_components.luma_home.async_setup_entry", return_value=True):
        result = await hass.config_entries.flow.async_configure(result["flow_id"], {"streamer_remote": remote.entity_id})
    assert result["type"] is FlowResultType.CREATE_ENTRY
    assert result["title"] == "Streamer"
    assert result["data"]["streamer_only"] is True
    assert result["options"]["streamer_remote"] == remote.entity_id
