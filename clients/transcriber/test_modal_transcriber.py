"""The scaling of modal_transcriber.py: the real modal package with a fake of its server."""
import unittest
from unittest import mock

import modal
from modal_proto import api_pb2

import modal_transcriber


class FakeServer:
    """Answers whether the calls are finished; [status] is the result of each one which ended, None if it expired."""

    def __init__(self):
        self.running = set()
        self.status = {}
        self.started = 0
        self.broken = None

    async def FunctionGetOutputs(self, request, **_):
        if self.broken:
            raise self.broken
        call = request.function_call_id
        if call in self.running:
            return api_pb2.FunctionGetOutputsResponse(num_unfinished_inputs=1)
        status = self.status.get(call)
        if status is None:
            return api_pb2.FunctionGetOutputsResponse(num_unfinished_inputs=0)
        result = api_pb2.GenericResult(status=status, exception="ended")
        return api_pb2.FunctionGetOutputsResponse(outputs=[api_pb2.FunctionGetOutputsItem(result=result)])

    def spawn(self, _index):
        self.started += 1
        call = f"fc-{self.started}"
        self.running.add(call)
        return mock.Mock(object_id=call)

    def call(self, call_id):
        from modal._functions import _Invocation
        import asyncio

        def get(timeout):
            return asyncio.run(_Invocation(self, call_id, None).poll_function(timeout=timeout))

        def cancel(terminate_containers):
            self.running.remove(call_id)
        return mock.Mock(get=get, cancel=cancel)


class ScaleTest(unittest.TestCase):
    def setUp(self):
        self.server = FakeServer()
        self.state = {}
        self.has_work = mock.Mock(return_value=True)
        for patch in (mock.patch.object(modal_transcriber, "has_work", self.has_work),
                      mock.patch.object(modal_transcriber, "state", self.state),
                      mock.patch.object(modal_transcriber, "transcribe", mock.Mock(spawn=self.server.spawn)),
                      mock.patch.object(modal.FunctionCall, "from_id", self.server.call)):
            patch.start()
            self.addCleanup(patch.stop)

    def scale(self, clients=None):
        return modal_transcriber.scale.local(clients)

    def test_the_hourly_run_leaves_running_clients_alone(self):
        self.scale(3)
        for _ in range(3):
            self.assertEqual([0, 1, 2], self.scale())
        self.assertEqual({"fc-1", "fc-2", "fc-3"}, self.server.running)
        self.assertEqual(3, self.server.started)

    def test_replaces_the_clients_which_ended(self):
        self.scale(4)
        self.server.running -= {"fc-1", "fc-2", "fc-3"}
        self.server.status = {"fc-1": api_pb2.GenericResult.GENERIC_STATUS_TIMEOUT,
                              "fc-2": api_pb2.GenericResult.GENERIC_STATUS_FAILURE}
        self.scale()
        self.assertEqual({"fc-4", "fc-5", "fc-6", "fc-7"}, self.server.running)

    def test_starts_no_client_while_no_video_waits(self):
        self.has_work.return_value = False
        self.assertEqual([], self.scale(2))
        self.assertEqual(0, self.server.started)
        self.has_work.return_value = True
        self.assertEqual([0, 1], self.scale())
        self.has_work.reset_mock()
        self.scale()
        self.scale(0)
        self.has_work.assert_not_called()

    def test_scales_down_to_none(self):
        self.scale(3)
        self.assertEqual([0], self.scale(1))
        self.assertEqual({"fc-1"}, self.server.running)
        self.assertEqual([], self.scale(0))
        self.assertEqual([], self.scale())
        self.assertEqual(set(), self.server.running)

    def test_starts_nothing_while_modal_cannot_tell(self):
        self.scale(3)
        self.server.broken = modal.exception.ServiceError("unavailable")
        with self.assertRaises(modal.exception.ServiceError):
            self.scale()
        self.assertEqual(3, self.server.started)
        self.server.broken = None
        self.assertEqual([0, 1, 2], self.scale())
        self.assertEqual(3, self.server.started)

    def test_a_client_started_before_a_failure_is_known(self):
        with mock.patch.object(modal_transcriber.transcribe, "spawn",
                               side_effect=[mock.Mock(object_id="fc-1"), modal.exception.ServiceError("unavailable")]):
            with self.assertRaises(modal.exception.ServiceError):
                self.scale(2)
        self.assertEqual({0: "fc-1"}, self.state["calls"])

    def test_a_timeout_the_client_ended_with_is_no_running_client(self):
        for error in (TimeoutError("timed out"), modal.exception.FunctionTimeoutError(), modal.exception.OutputExpiredError()):
            self.assertFalse(modal_transcriber.is_running(mock.Mock(get=mock.Mock(side_effect=error))), repr(error))


if __name__ == "__main__":
    unittest.main()
